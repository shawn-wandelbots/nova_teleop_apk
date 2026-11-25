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

    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    dst.sin_port = htons(static_cast<uint16_t>(port));
    if (inet_pton(AF_INET, ip.c_str(), &dst.sin_addr) != 1) return fail("inet_pton failed");

    fd_ = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd_ < 0) return fail(std::string("socket: ") + strerror(errno));
    // connect() on UDP only fixes the destination; it sends nothing.
    if (connect(fd_, reinterpret_cast<sockaddr*>(&dst), sizeof(dst)) != 0) {
        std::string m = std::string("connect: ") + strerror(errno);
        close(fd_);
        fd_ = -1;
        return fail(m);
    }
    fcntl(fd_, F_SETFL, fcntl(fd_, F_GETFL, 0) | O_NONBLOCK);  // a full socket buffer must not stall the tick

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
        ssize_t r = send(fd_, buf, n, 0);
        if (r == static_cast<ssize_t>(n)) {
            sent_++;
            if (sample_t == last_sent_sample) repeats_++;
            last_sent_sample = sample_t;
            last_had_body_.store(f.has_body);
            last_send_mono_ns_.store(now);
        } else {
            send_errors_++;
            if (logged_errors < 5) {
                ++logged_errors;
                LOGW("send failed: %s", strerror(errno));
            }
        }
    }
}
