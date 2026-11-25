// NTB1 datagram packer. Plain C++17, no Android / OpenXR dependencies.
// Layout: nova_teleop_bridge/docs/WIRE_FORMAT.md (reference decoder: teleop_common/wire.py).
#pragma once
#include <cstddef>
#include <cstdint>

namespace ntb {

constexpr uint8_t kVersion = 1;
constexpr uint8_t kFlagHead = 0x01;   // head pose valid
constexpr uint8_t kFlagLeft = 0x02;   // left controller pose + inputs valid
constexpr uint8_t kFlagRight = 0x04;  // right controller pose + inputs valid
constexpr uint8_t kFlagBody = 0x08;   // 24 body joints follow
// 0x80 (SYNTHETIC) is reserved for the bridge's fake SDK; this packer can never emit it.

constexpr uint8_t kBtnAxisClick = 0x01;
constexpr uint8_t kBtnKeyOne = 0x02;  // A (right) / X (left)
constexpr uint8_t kBtnKeyTwo = 0x04;  // B (right) / Y (left)

constexpr int kBodyJoints = 24;
constexpr size_t kSizeNoBody = 160;
constexpr size_t kSizeWithBody = 832;
constexpr int kDefaultPort = 39500;

// x, y, z, qx, qy, qz, qw
struct Pose {
    float v[7] = {0.f, 0.f, 0.f, 0.f, 0.f, 0.f, 1.f};
};

struct Controller {
    float axis_x = 0.f;
    float axis_y = 0.f;
    float trigger = 0.f;
    float grip = 0.f;
    bool axis_click = false;
    bool key_one = false;
    bool key_two = false;
};

struct Frame {
    uint32_t session = 0;
    uint32_t seq = 0;
    uint64_t t_send_ns = 0;  // sender wall clock when the datagram is packed
    uint64_t t_sdk_ns = 0;   // wall clock of the tracking sample (changes only with a new sample)
    bool head_valid = false;
    bool left_valid = false;
    bool right_valid = false;
    bool has_body = false;
    Pose head;
    Pose left_pose;
    Pose right_pose;
    Controller left;
    Controller right;
    Pose body[kBodyJoints];
};

// zlib-compatible CRC-32.
uint32_t crc32(const uint8_t* data, size_t len);

// Writes one datagram. Returns its size (160 or 832), or 0 if `cap` is too small.
size_t pack(const Frame& f, uint8_t* out, size_t cap);

// True if every float that pack() would write is finite.
bool is_finite(const Frame& f);

// True for ports owned by the robot's own teleop stack (must never be a destination).
bool port_forbidden(int port);

}  // namespace ntb
