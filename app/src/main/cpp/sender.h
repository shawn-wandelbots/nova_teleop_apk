// UDP sender thread: fixed rate, always the newest tracking sample, silent when it has none.
// POSIX sockets + pthreads only (no Android / OpenXR), so it is host-testable.
#pragma once
#include <netinet/in.h>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

#include "wire.h"

uint64_t mono_ns();
uint64_t wall_ns();

class Sender {
   public:
    ~Sender();

    // Opens the socket and starts the thread. Refuses an empty/invalid IP and forbidden ports.
    bool start(const std::string& ip, int port, double rate_hz, double stale_ms, std::string* err);
    void stop();
    bool started() const { return thread_.joinable(); }

    // The gate. While false nothing is sent (the robot treats silence as loss of input).
    void set_enabled(bool on) { enabled_.store(on); }

    // Hands over a new tracking sample. session/seq/t_send_ns are filled in by the sender;
    // t_sdk_ns must be the wall clock of the sample. `sample_mono_ns` is used for the stale cut-off.
    void publish(const ntb::Frame& f, uint64_t sample_mono_ns);

    uint32_t session() const { return session_; }
    uint64_t sent() const { return sent_.load(); }
    uint64_t repeats() const { return repeats_.load(); }          // datagrams that re-sent an old sample
    uint64_t stale_ticks() const { return stale_ticks_.load(); }  // ticks skipped: no fresh sample
    uint64_t nan_ticks() const { return nan_ticks_.load(); }      // ticks skipped: non-finite values
    uint64_t send_errors() const { return send_errors_.load(); }
    uint64_t reopens() const { return reopens_.load(); }           // socket re-created after send failures
    // Called from other threads (network change, same robot found at a new address). The sender
    // thread applies them before its next send, so the socket is only ever touched by one thread.
    bool retarget(const std::string& ip, int port, std::string* err);
    void request_reopen() { reopen_requested_.store(true); }

    uint64_t last_send_mono_ns() const { return last_send_mono_ns_.load(); }
    bool last_sent_had_body() const { return last_had_body_.load(); }

   private:
    void run();
    // (Re)opens the UDP socket to dst_. After the headset sleeps or Wi-Fi reconnects, Android
    // kills the old socket and every send on it fails for good: a fresh socket is the only cure.
    bool open_socket(std::string* err);

    int fd_ = -1;
    sockaddr_in dst_{};
    std::atomic<uint64_t> reopens_{0};
    std::atomic<bool> reopen_requested_{false};
    std::atomic<bool> retarget_pending_{false};
    std::mutex target_mu_;
    sockaddr_in new_dst_{};
    uint32_t session_ = 0;
    uint64_t period_ns_ = 10000000;
    uint64_t stale_ns_ = 100000000;
    std::thread thread_;
    std::atomic<bool> run_{false};
    std::atomic<bool> enabled_{false};

    std::mutex mu_;
    bool have_sample_ = false;
    ntb::Frame sample_;
    uint64_t sample_mono_ns_ = 0;

    std::atomic<uint64_t> sent_{0}, repeats_{0}, stale_ticks_{0}, nan_ticks_{0}, send_errors_{0};
    std::atomic<uint64_t> last_send_mono_ns_{0};
    std::atomic<bool> last_had_body_{false};
};
