#include "wire.h"

#include <cmath>
#include <cstring>

namespace ntb {

uint32_t crc32(const uint8_t* data, size_t len) {
    static uint32_t table[256];
    static bool init = false;
    if (!init) {
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
            table[i] = c;
        }
        init = true;
    }
    uint32_t c = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) c = table[(c ^ data[i]) & 0xFFu] ^ (c >> 8);
    return c ^ 0xFFFFFFFFu;
}

namespace {

// Explicit little-endian writers: independent of host byte order and struct padding.
void put_u8(uint8_t*& p, uint8_t v) { *p++ = v; }
void put_u32(uint8_t*& p, uint32_t v) {
    for (int i = 0; i < 4; ++i) *p++ = static_cast<uint8_t>(v >> (8 * i));
}
void put_u64(uint8_t*& p, uint64_t v) {
    for (int i = 0; i < 8; ++i) *p++ = static_cast<uint8_t>(v >> (8 * i));
}
void put_f32(uint8_t*& p, float f) {
    uint32_t u;
    static_assert(sizeof(u) == sizeof(f), "float must be 32 bit");
    std::memcpy(&u, &f, sizeof(u));
    put_u32(p, u);
}
void put_pose(uint8_t*& p, const Pose& pose) {
    for (float v : pose.v) put_f32(p, v);
}
void put_controller(uint8_t*& p, const Controller& c) {
    put_f32(p, c.axis_x);
    put_f32(p, c.axis_y);
    put_f32(p, c.trigger);
    put_f32(p, c.grip);
    put_u8(p, static_cast<uint8_t>((c.axis_click ? kBtnAxisClick : 0) | (c.key_one ? kBtnKeyOne : 0) |
                                   (c.key_two ? kBtnKeyTwo : 0)));
    put_u8(p, 0);
    put_u8(p, 0);
    put_u8(p, 0);
}
bool finite_pose(const Pose& p) {
    for (float v : p.v)
        if (!std::isfinite(v)) return false;
    return true;
}
bool finite_controller(const Controller& c) {
    return std::isfinite(c.axis_x) && std::isfinite(c.axis_y) && std::isfinite(c.trigger) && std::isfinite(c.grip);
}

}  // namespace

size_t pack(const Frame& f, uint8_t* out, size_t cap) {
    const size_t size = f.has_body ? kSizeWithBody : kSizeNoBody;
    if (out == nullptr || cap < size) return 0;
    uint8_t* p = out;
    put_u8(p, 'N');
    put_u8(p, 'T');
    put_u8(p, 'B');
    put_u8(p, '1');
    put_u8(p, kVersion);
    put_u8(p, static_cast<uint8_t>((f.head_valid ? kFlagHead : 0) | (f.left_valid ? kFlagLeft : 0) |
                                   (f.right_valid ? kFlagRight : 0) | (f.has_body ? kFlagBody : 0)));
    put_u8(p, f.has_body ? kBodyJoints : 0);
    put_u8(p, 0);
    put_u32(p, f.session);
    put_u32(p, f.seq);
    put_u64(p, f.t_send_ns);
    put_u64(p, f.t_sdk_ns);
    put_pose(p, f.head);
    put_pose(p, f.left_pose);
    put_pose(p, f.right_pose);
    put_controller(p, f.left);
    put_controller(p, f.right);
    if (f.has_body)
        for (const Pose& j : f.body) put_pose(p, j);
    put_u32(p, crc32(out, static_cast<size_t>(p - out)));
    return static_cast<size_t>(p - out);
}

bool is_finite(const Frame& f) {
    if (!finite_pose(f.head) || !finite_pose(f.left_pose) || !finite_pose(f.right_pose)) return false;
    if (!finite_controller(f.left) || !finite_controller(f.right)) return false;
    if (f.has_body)
        for (const Pose& j : f.body)
            if (!finite_pose(j)) return false;
    return true;
}

bool port_forbidden(int port) { return port == 25618 || port == 25619 || port == 15000 || port == 51000; }

}  // namespace ntb
