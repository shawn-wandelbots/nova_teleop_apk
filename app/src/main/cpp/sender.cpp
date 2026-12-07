#include "sender.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstring>

#include "config.h"
#include "log.h"

uint64_t mono_ns() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

uint64_t wall_ns() {
    timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

Sender::~Sender() { stop(); }

bool Sender::start(const std::string& ip, int port, double rate_hz, double stale_ms, std::string* err) {
    auto fail = [&](const std::string& m) {
        if (err) *err = m;
        return false;
    };
    if (started()) return fail("already started");
    if (ip.empty() || !is_ipv4_literal(ip)) return fail("no valid robot_ip");
    if (port < 1 || port > 65535 || ntb::port_forbidden(port)) return fail("port not allowed");
    if (!(rate_hz >= 1.0 && rate_hz <= 500.0)) return fail("rate out of range");

    dst_ = sockaddr_in{};
    dst_.sin_family = AF_INET;
    dst_.sin_port = htons(static_cast<uint16_t>(port));
    if (inet_pton(AF_INET, ip.c_str(), &dst_.sin_addr) != 1) return fail("inet_pton failed");
    std::string open_err;
    if (!open_socket(&open_err)) {
        // No network yet (Wi-Fi down, address not assigned): start anyway. The send loop opens the
        // socket again as soon as sending is possible, so the headset can come up before the network.
        if (errno != ENETUNREACH && errno != ENETDOWN && errno != EHOSTUNREACH && errno != EADDRNOTAVAIL)
            return fail(open_err);
        LOGW("send socket not opened yet (%s): will retry", open_err.c_str());
        reopen_requested_.store(true);
    }

    // Random per sender start, as WIRE_FORMAT.md requires.
    session_ = 0;
    if (FILE* f = fopen("/dev/urandom", "rb")) {
        if (fread(&session_, sizeof(session_), 1, f) != 1) session_ = 0;
        fclose(f);
    }
    if (session_ == 0) session_ = static_cast<uint32_t>(wall_ns() ^ (mono_ns() << 7) ^ static_cast<uint64_t>(getpid()));

    period_ns_ = static_cast<uint64_t>(1e9 / rate_hz);
    stale_ns_ = static_cast<uint64_t>(stale_ms * 1e6);
    run_.store(true);
    thread_ = std::thread([this] { run(); });
    return true;
}

bool Sender::open_socket(std::string* err) {
    if (fd_ >= 0) {
        close(fd_);
        fd_ = -1;
    }
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        if (err) *err = std::string("socket: ") + strerror(errno);
        return false;
    }
    // connect() on UDP only fixes the destination; it sends nothing.
    if (connect(fd, reinterpret_cast<sockaddr*>(&dst_), sizeof(dst_)) != 0) {
        if (err) *err = std::string("connect: ") + strerror(errno);
        close(fd);
        return false;
    }
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);  // a full socket buffer must not stall the tick
    fd_ = fd;
    return true;
}

bool Sender::retarget(const std::string& ip, int port, std::string* err) {
    if (ip.empty() || !is_ipv4_literal(ip)) {
        if (err) *err = "no valid robot ip";
        return false;
    }
    if (port < 1 || port > 65535 || ntb::port_forbidden(port)) {
        if (err) *err = "port not allowed";
        return false;
    }
    sockaddr_in d{};
    d.sin_family = AF_INET;
    d.sin_port = htons(static_cast<uint16_t>(port));
    if (inet_pton(AF_INET, ip.c_str(), &d.sin_addr) != 1) {
        if (err) *err = "inet_pton failed";
        return false;
    }
    {
        std::lock_guard<std::mutex> lock(target_mu_);
        new_dst_ = d;
    }
    retarget_pending_.store(true);
    return true;
}

void Sender::stop() {
    run_.store(false);
    if (thread_.joinable()) thread_.join();
    if (fd_ >= 0) {
        close(fd_);
        fd_ = -1;
    }
}

void Sender::publish(const ntb::Frame& f, uint64_t sample_mono_ns) {
    std::lock_guard<std::mutex> lock(mu_);
    sample_ = f;
    sample_mono_ns_ = sample_mono_ns;
    have_sample_ = true;
}

void Sender::run() {
    uint8_t buf[ntb::kSizeWithBody];
    uint32_t seq = 0;
    uint64_t last_sent_sample = 0;
    int logged_errors = 0;
    uint64_t last_reopen_ns = 0;
    uint64_t next = mono_ns();
    while (run_.load()) {
        next += period_ns_;
        uint64_t now = mono_ns();
        if (next + period_ns_ < now) next = now;  // fell behind: do not burst to catch up
        timespec ts;
        ts.tv_sec = static_cast<time_t>(next / 1000000000ull);
        ts.tv_nsec = static_cast<long>(next % 1000000000ull);
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr);
        if (!run_.load()) break;
        if (retarget_pending_.exchange(false)) {
            {
                std::lock_guard<std::mutex> lock(target_mu_);
                dst_ = new_dst_;
            }
            std::string e;
            if (open_socket(&e)) {
                reopens_++;
                LOGI("send target changed: socket re-opened");
            } else {
                LOGW("send target changed but the socket could not be opened: %s", e.c_str());
            }
        } else if (reopen_requested_.exchange(false)) {
            std::string e;
            if (open_socket(&e)) {
                reopens_++;
                LOGI("send socket re-opened (network change)");
            } else {
                LOGW("could not re-open the send socket: %s", e.c_str());
            }
        }
        if (!enabled_.load()) continue;

        ntb::Frame f;
        uint64_t sample_t;
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (!have_sample_) {
                stale_ticks_++;
                continue;
            }
            f = sample_;
            sample_t = sample_mono_ns_;
        }
        now = mono_ns();
        if (now > sample_t && now - sample_t > stale_ns_) {  // frame loop stalled: go silent
            stale_ticks_++;
            continue;
        }
        if (!ntb::is_finite(f)) {
            nan_ticks_++;
            continue;
        }
        f.session = session_;
        f.seq = ++seq;  // starts at 1, +1 per datagram
        f.t_send_ns = wall_ns();
        size_t n = ntb::pack(f, buf, sizeof(buf));
        if (n == 0) continue;
        errno = ENETDOWN;  // no socket yet: counts as a send failure and triggers a re-open below
        ssize_t r = fd_ >= 0 ? send(fd_, buf, n, 0) : -1;
        if (r == static_cast<ssize_t>(n)) {
            logged_errors = 0;
            sent_++;
            if (sample_t == last_sent_sample) repeats_++;
            last_sent_sample = sample_t;
            last_had_body_.store(f.has_body);
            last_send_mono_ns_.store(now);
        } else {
            send_errors_++;
            const int e = errno;
            if (logged_errors < 5) {
                ++logged_errors;
                LOGW("send failed: %s", strerror(e));
            }
            // A full buffer clears by itself. Anything else (network gone after sleep, socket
            // destroyed by the system) needs a new socket: try at most twice a second.
            if (e != EAGAIN && e != EWOULDBLOCK && e != ENOBUFS && now - last_reopen_ns > 500000000ull) {
                last_reopen_ns = now;
                std::string err;
                if (open_socket(&err)) {
                    reopens_++;
                    LOGI("send socket re-opened after failure (%s)", strerror(e));
                } else if (logged_errors < 5) {
                    LOGW("could not re-open the send socket: %s", err.c_str());
                }
            }
        }
    }
}
