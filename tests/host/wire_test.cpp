// Host test for the NTB1 packer, the config parser and the sender thread.
// Writes sample datagrams + the values that went into them; verify_packets.py decodes them with the
// bridge's Python reference decoder (teleop_common/wire.py) and compares every field.
#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <sstream>
#include <string>
#include <vector>

#include "config.h"
#include "sender.h"
#include "wire.h"

static int g_failures = 0;
#define CHECK(cond)                                                          \
    do {                                                                     \
        if (!(cond)) {                                                       \
            ++g_failures;                                                    \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        }                                                                    \
    } while (0)

// A unit quaternion that is different for every k, so that swapped fields are detected.
static ntb::Pose make_pose(int k) {
    ntb::Pose p;
    p.v[0] = 0.125f * k + 0.01f;
    p.v[1] = 1.0f + 0.03125f * k;
    p.v[2] = -0.5f - 0.0625f * k;
    double a = 0.1 + 0.07 * k;
    double ax = std::sin(0.3 * k + 0.2), ay = std::cos(0.5 * k + 0.1), az = 0.4 + 0.01 * k;
    double n = std::sqrt(ax * ax + ay * ay + az * az);
    p.v[3] = static_cast<float>(ax / n * std::sin(a / 2));
    p.v[4] = static_cast<float>(ay / n * std::sin(a / 2));
    p.v[5] = static_cast<float>(az / n * std::sin(a / 2));
    p.v[6] = static_cast<float>(std::cos(a / 2));
    return p;
}

static void json_pose(FILE* f, const ntb::Pose& p) {
    std::fprintf(f, "[");
    for (int i = 0; i < 7; ++i) std::fprintf(f, "%s%.9g", i ? ", " : "", static_cast<double>(p.v[i]));
    std::fprintf(f, "]");
}

static void json_ctrl(FILE* f, const ntb::Controller& c) {
    std::fprintf(f, "{\"axis_x\": %.9g, \"axis_y\": %.9g, \"trigger\": %.9g, \"grip\": %.9g, "
                    "\"axis_click\": %s, \"key_one\": %s, \"key_two\": %s}",
                 static_cast<double>(c.axis_x), static_cast<double>(c.axis_y), static_cast<double>(c.trigger),
                 static_cast<double>(c.grip), c.axis_click ? "true" : "false", c.key_one ? "true" : "false",
                 c.key_two ? "true" : "false");
}

static void write_case(FILE* bin, FILE* json, bool first, const char* name, const ntb::Frame& f) {
    uint8_t buf[ntb::kSizeWithBody];
    size_t n = ntb::pack(f, buf, sizeof(buf));
    CHECK(n == (f.has_body ? ntb::kSizeWithBody : ntb::kSizeNoBody));
    uint8_t len[2] = {static_cast<uint8_t>(n & 0xFF), static_cast<uint8_t>(n >> 8)};
    std::fwrite(len, 1, 2, bin);
    std::fwrite(buf, 1, n, bin);
    std::fprintf(json, "%s\n  {\"name\": \"%s\", \"size\": %zu, \"session\": %u, \"seq\": %u, \"t_send_ns\": %llu, "
                       "\"t_sdk_ns\": %llu,\n   \"head_valid\": %s, \"left_valid\": %s, \"right_valid\": %s, \"has_body\": %s,\n   \"head\": ",
                 first ? "" : ",", name, n, f.session, f.seq, static_cast<unsigned long long>(f.t_send_ns),
                 static_cast<unsigned long long>(f.t_sdk_ns), f.head_valid ? "true" : "false",
                 f.left_valid ? "true" : "false", f.right_valid ? "true" : "false", f.has_body ? "true" : "false");
    json_pose(json, f.head);
    std::fprintf(json, ",\n   \"left_pose\": ");
    json_pose(json, f.left_pose);
    std::fprintf(json, ",\n   \"right_pose\": ");
    json_pose(json, f.right_pose);
    std::fprintf(json, ",\n   \"left\": ");
    json_ctrl(json, f.left);
    std::fprintf(json, ",\n   \"right\": ");
    json_ctrl(json, f.right);
    std::fprintf(json, ",\n   \"body\": ");
    if (f.has_body) {
        std::fprintf(json, "[");
        for (int i = 0; i < ntb::kBodyJoints; ++i) {
            std::fprintf(json, "%s\n     ", i ? "," : "");
            json_pose(json, f.body[i]);
        }
        std::fprintf(json, "]");
    } else {
        std::fprintf(json, "null");
    }
    std::fprintf(json, "}");
}

static ntb::Frame full_frame(bool body) {
    ntb::Frame f;
    f.session = 0xC0FFEE42u;
    f.seq = body ? 7 : 1;
    f.t_send_ns = 1795000000123456789ull;
    f.t_sdk_ns = 1795000000111222333ull;
    f.head_valid = f.left_valid = f.right_valid = true;
    f.head = make_pose(1);
    f.left_pose = make_pose(2);
    f.right_pose = make_pose(3);
    f.left = {-0.25f, 0.75f, 0.5f, 0.125f, true, false, true};
    f.right = {0.6f, -0.9f, 1.0f, 0.3f, false, true, false};
    f.has_body = body;
    if (body)
        for (int i = 0; i < ntb::kBodyJoints; ++i) f.body[i] = make_pose(10 + i);
    return f;
}

static void test_wire(const std::string& out_dir) {
    // zlib CRC-32 check value
    CHECK(ntb::crc32(reinterpret_cast<const uint8_t*>("123456789"), 9) == 0xCBF43926u);

    uint8_t small[ntb::kSizeNoBody - 1];
    CHECK(ntb::pack(full_frame(false), small, sizeof(small)) == 0);
    uint8_t mid[ntb::kSizeWithBody - 1];
    CHECK(ntb::pack(full_frame(true), mid, sizeof(mid)) == 0);
    CHECK(ntb::pack(full_frame(false), mid, sizeof(mid)) == ntb::kSizeNoBody);

    // Header bytes of a body frame, checked directly against WIRE_FORMAT.md.
    uint8_t buf[ntb::kSizeWithBody];
    CHECK(ntb::pack(full_frame(true), buf, sizeof(buf)) == ntb::kSizeWithBody);
    CHECK(std::memcmp(buf, "NTB1", 4) == 0);
    CHECK(buf[4] == 1 && buf[5] == 0x0F && buf[6] == 24 && buf[7] == 0);
    CHECK(buf[8] == 0x42 && buf[9] == 0xEE && buf[10] == 0xFF && buf[11] == 0xC0);  // little-endian session
    CHECK(buf[12] == 7 && buf[13] == 0);
    CHECK((buf[5] & 0x80) == 0);  // SYNTHETIC can never be set by the app

    ntb::Frame nan = full_frame(false);
    CHECK(ntb::is_finite(nan));
    nan.left.trigger = std::numeric_limits<float>::quiet_NaN();
    CHECK(!ntb::is_finite(nan));
    for (int p : {25618, 25619, 15000, 51000}) CHECK(ntb::port_forbidden(p));
    CHECK(!ntb::port_forbidden(39500));

    FILE* bin = std::fopen((out_dir + "/packets.bin").c_str(), "wb");
    FILE* json = std::fopen((out_dir + "/expected.json").c_str(), "w");
    if (!bin || !json) {
        std::fprintf(stderr, "cannot write to %s\n", out_dir.c_str());
        std::exit(2);
    }
    std::fprintf(json, "[");
    write_case(bin, json, true, "no_body_all_valid", full_frame(false));
    write_case(bin, json, false, "body_all_valid", full_frame(true));

    ntb::Frame head_only;  // controllers lost: flags clear, poses identity, inputs zero
    head_only.session = 1;
    head_only.seq = 0xFFFFFFFFu;
    head_only.t_send_ns = 0xFFFFFFFFFFFFFFFFull;
    head_only.t_sdk_ns = 1;
    head_only.head_valid = true;
    head_only.head = make_pose(5);
    write_case(bin, json, false, "head_only", head_only);

    ntb::Frame right_body = full_frame(true);  // left controller missing, right buttons all pressed
    right_body.seq = 123456;
    right_body.left_valid = false;
    right_body.left_pose = ntb::Pose();
    right_body.left = ntb::Controller();
    right_body.right = {1.0f, -1.0f, 0.0f, 1.0f, true, true, true};
    write_case(bin, json, false, "right_and_body", right_body);

    ntb::Frame nothing;  // nothing tracked at all
    nothing.session = 0x80000000u;
    nothing.seq = 2;
    write_case(bin, json, false, "nothing_valid", nothing);
    std::fprintf(json, "\n]\n");
    std::fclose(bin);
    std::fclose(json);
}

// The settings file written by the Java setup screen (TeleopSettings.java, produced by the Java
// host test that runs first) must be read by the native parser without a single complaint.
static void test_settings_file_from_java(const std::string& out_dir) {
    std::ifstream in(out_dir + "/settings_from_java.conf");
    CHECK(static_cast<bool>(in));
    std::stringstream ss;
    ss << in.rdbuf();
    Config c;
    std::vector<std::string> errors;
    config_parse_text(c, ss.str(), &errors);
    for (const auto& e : errors) std::printf("settings_from_java.conf: %s\n", e.c_str());
    CHECK(errors.empty());
    std::string e;
    CHECK(config_validate(c, &e));
    CHECK(c.robot_ip == "192.168.1.20" && c.robot_port == 39510 && c.rate_hz == 90.0);
    CHECK(c.passthrough == "fb" && !c.keep_running_unworn && c.discovery_port == 39511);
    for (const char* bad : {"discovery_port = 25618", "discovery_port = 80", "discovery_port = x"}) {
        Config d;
        std::vector<std::string> es;
        config_parse_text(d, bad, &es);
        CHECK(es.size() == 1 && d.discovery_port == 39501);
    }
}

static void test_config() {
    Config c;
    std::vector<std::string> errs;
    CHECK(c.robot_ip.empty() && c.robot_port == 39500 && c.rate_hz == 100.0 && c.passthrough == "auto");
    config_parse_text(c,
                      "# comment\n[teleop]\nrobot_ip = 192.168.1.20\nrobot_port=40000 ; trailing\n"
                      "rate_hz = 50\npassthrough = \"fb\"\nkeep_running_unworn = false\n\n",
                      &errs);
    CHECK(errs.empty());
    CHECK(c.robot_ip == "192.168.1.20" && c.robot_port == 40000 && c.rate_hz == 50.0 && c.passthrough == "fb" &&
          !c.keep_running_unworn);
    std::string e;
    CHECK(config_validate(c, &e));
    for (const char* bad : {"robot_port = 25618", "robot_port = 25619", "robot_port = 15000", "robot_port = 51000",
                            "robot_port = 0", "robot_port = 70000", "robot_port = 39500x", "robot_ip = robot.local",
                            "robot_ip = 1.2.3", "robot_ip = 1.2.3.256", "robot_ip = 1.2.3.4.5", "rate_hz = 0",
                            "rate_hz = 1000", "rate_hz = nan", "passthrough = maybe", "keep_running_unworn = 2",
                            "reference_space = floor", "nonsense = 1", "no equals sign"}) {
        Config d;
        std::vector<std::string> es;
        config_parse_text(d, bad, &es);
        if (es.size() != 1) std::fprintf(stderr, "expected an error for: %s\n", bad);
        CHECK(es.size() == 1);
        CHECK(d.robot_port == 39500 && d.robot_ip.empty());  // a rejected value never changes the config
    }
    CHECK(is_ipv4_literal("10.0.0.1") && !is_ipv4_literal("") && !is_ipv4_literal("10.0.0.") && !is_ipv4_literal(" 1.2.3.4"));
}

// Sender over loopback only (127.0.0.1, ephemeral port): sequence numbers, repeats, stale cut-off, gate.
static int recv_all(int fd, int wait_ms, std::vector<std::vector<uint8_t>>* out) {
    int n = 0;
    uint64_t end = mono_ns() + static_cast<uint64_t>(wait_ms) * 1000000ull;
    while (mono_ns() < end) {
        pollfd p{fd, POLLIN, 0};
        if (poll(&p, 1, 10) > 0) {
            uint8_t buf[2048];
            ssize_t r = recv(fd, buf, sizeof(buf), 0);
            if (r > 0) {
                ++n;
                if (out) out->emplace_back(buf, buf + r);
            }
        }
    }
    return n;
}

static uint32_t rd_u32(const std::vector<uint8_t>& d, size_t off) {
    return d[off] | (d[off + 1] << 8) | (d[off + 2] << 16) | (static_cast<uint32_t>(d[off + 3]) << 24);
}
static uint64_t rd_u64(const std::vector<uint8_t>& d, size_t off) {
    return rd_u32(d, off) | (static_cast<uint64_t>(rd_u32(d, off + 4)) << 32);
}

static void test_sender() {
    std::string err;
    {
        Sender s;
        CHECK(!s.start("", 39500, 100, 100, &err));             // no IP: never sends
        CHECK(!s.start("127.0.0.1", 25618, 100, 100, &err));    // robot's own ports are refused
        CHECK(!s.start("127.0.0.1", 51000, 100, 100, &err));
        CHECK(!s.start("localhost", 39500, 100, 100, &err));
        CHECK(!s.started());
    }
    int rx = socket(AF_INET, SOCK_DGRAM, 0);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    CHECK(bind(rx, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);
    socklen_t len = sizeof(addr);
    getsockname(rx, reinterpret_cast<sockaddr*>(&addr), &len);
    int port = ntohs(addr.sin_port);
    if (ntb::port_forbidden(port)) {
        std::fprintf(stderr, "ephemeral port collided with a forbidden port, skipping sender test\n");
        close(rx);
        return;
    }

    Sender s;
    CHECK(s.start("127.0.0.1", port, 100.0, 100.0, &err));
    // 1. enabled but no sample yet -> silence
    s.set_enabled(true);
    CHECK(recv_all(rx, 150, nullptr) == 0);
    // 2. gate closed -> silence even with fresh samples
    s.set_enabled(false);
    ntb::Frame f = full_frame(true);
    f.t_sdk_ns = wall_ns();
    s.publish(f, mono_ns());
    CHECK(recv_all(rx, 150, nullptr) == 0);
    // 3. fresh samples at ~72 Hz for 0.5 s -> ~50 datagrams at 100 Hz, some of them repeats
    s.set_enabled(true);
    std::vector<std::vector<uint8_t>> got;
    uint64_t end = mono_ns() + 500000000ull;
    while (mono_ns() < end) {
        f.t_sdk_ns = wall_ns();
        s.publish(f, mono_ns());
        recv_all(rx, 14, &got);
    }
    // 4. samples stop -> silent within stale_ms (100 ms); allow scheduling slack before counting
    recv_all(rx, 130, &got);
    int late = recv_all(rx, 300, nullptr);
    CHECK(late == 0);
    std::fprintf(stderr, "sender test: %zu datagrams in ~0.6 s, repeats %llu, stale ticks %llu\n", got.size(),
                 static_cast<unsigned long long>(s.repeats()), static_cast<unsigned long long>(s.stale_ticks()));
    CHECK(got.size() >= 40 && got.size() <= 66);
    CHECK(s.repeats() > 0 && s.stale_ticks() > 0);
    uint64_t prev_sdk = 0;
    for (size_t i = 0; i < got.size(); ++i) {
        CHECK(got[i].size() == ntb::kSizeWithBody);
        if (got[i].size() != ntb::kSizeWithBody) continue;
        CHECK(rd_u32(got[i], 8) == s.session());
        CHECK(rd_u32(got[i], 12) == i + 1);                         // seq starts at 1, +1 per datagram
        CHECK(rd_u64(got[i], 16) >= rd_u64(got[i], 24));            // t_send >= t_sdk
        CHECK(rd_u64(got[i], 24) >= prev_sdk);                      // sample time never goes backwards
        prev_sdk = rd_u64(got[i], 24);
        CHECK(rd_u32(got[i], ntb::kSizeWithBody - 4) == ntb::crc32(got[i].data(), ntb::kSizeWithBody - 4));
    }
    // 5. non-finite sample -> nothing is sent
    ntb::Frame bad = full_frame(false);
    bad.head.v[0] = std::numeric_limits<float>::infinity();
    s.publish(bad, mono_ns());
    CHECK(recv_all(rx, 80, nullptr) == 0);
    CHECK(s.nan_ticks() > 0);
    s.stop();
    close(rx);
}

int main(int argc, char** argv) {
    std::string out_dir = argc > 1 ? argv[1] : ".";
    test_wire(out_dir);
    test_config();
    test_settings_file_from_java(out_dir);
    test_sender();
    if (g_failures) {
        std::fprintf(stderr, "%d C++ check(s) FAILED\n", g_failures);
        return 1;
    }
    std::printf("C++ host checks passed; wrote %s/packets.bin and %s/expected.json\n", out_dir.c_str(), out_dir.c_str());
    return 0;
}
