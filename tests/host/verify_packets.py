#!/usr/bin/env python3
"""Decode the datagrams written by wire_test with the bridge's reference decoder and compare.

    python3 verify_packets.py <dir with packets.bin + expected.json> <path to nova_teleop_bridge>
"""
import json
import os
import struct
import sys


def f32(x):
    """The float32 nearest to x, as Python float (what the wire can carry)."""
    return struct.unpack("<f", struct.pack("<f", x))[0]


def main():
    out_dir, bridge = sys.argv[1], sys.argv[2]
    sys.path.insert(0, os.path.abspath(bridge))
    from teleop_common import wire

    with open(os.path.join(out_dir, "packets.bin"), "rb") as fh:
        blob = fh.read()
    with open(os.path.join(out_dir, "expected.json")) as fh:
        expected = json.load(fh)

    packets, pos = [], 0
    while pos < len(blob):
        (n,) = struct.unpack_from("<H", blob, pos)
        packets.append(blob[pos + 2:pos + 2 + n])
        pos += 2 + n
    assert len(packets) == len(expected), (len(packets), len(expected))

    checked = 0

    def eq(what, got, want):
        nonlocal checked
        checked += 1
        if got != want:
            raise AssertionError("%s: decoded %r, written %r" % (what, got, want))

    def pose_eq(what, got, want):
        eq(what, tuple(got), tuple(f32(v) for v in want))

    for data, exp in zip(packets, expected):
        name = exp["name"]
        eq(name + ".size", len(data), exp["size"])
        fr = wire.unpack(data)  # raises WireError if the reference decoder rejects the datagram
        eq(name + ".session", fr.session, exp["session"])
        eq(name + ".seq", fr.seq, exp["seq"])
        eq(name + ".t_send_ns", fr.t_send_ns, exp["t_send_ns"])
        eq(name + ".t_sdk_ns", fr.t_sdk_ns, exp["t_sdk_ns"])
        flags = ((wire.FLAG_HEAD if exp["head_valid"] else 0) | (wire.FLAG_LEFT if exp["left_valid"] else 0)
                 | (wire.FLAG_RIGHT if exp["right_valid"] else 0) | (wire.FLAG_BODY if exp["has_body"] else 0))
        eq(name + ".flags", fr.flags, flags)
        pose_eq(name + ".head", fr.head, exp["head"])
        pose_eq(name + ".left_pose", fr.left_pose, exp["left_pose"])
        pose_eq(name + ".right_pose", fr.right_pose, exp["right_pose"])
        for side in ("left", "right"):
            c, e = getattr(fr, side), exp[side]
            for k in ("axis_x", "axis_y", "trigger", "grip"):
                eq("%s.%s.%s" % (name, side, k), getattr(c, k), f32(e[k]))
            for k in ("axis_click", "key_one", "key_two"):
                eq("%s.%s.%s" % (name, side, k), getattr(c, k), e[k])
        if exp["has_body"]:
            assert fr.body is not None and len(fr.body) == wire.BODY_JOINTS == 24
            for i in range(24):
                pose_eq("%s.body[%d]" % (name, i), fr.body[i], exp["body"][i])
        else:
            eq(name + ".body", fr.body, None)
        # The Python reference packer must reproduce the C++ datagram byte for byte.
        eq(name + ".repack", wire.pack(fr), data)
        print("ok  %-20s %3d bytes  flags=0x%02x  body=%s" % (name, len(data), fr.flags, "24 joints" if fr.body else "none"))

    # Negative checks: the reference decoder must reject a corrupted datagram.
    bad = bytearray(packets[0])
    bad[40] ^= 0x01
    try:
        wire.unpack(bytes(bad))
        raise AssertionError("corrupted datagram was accepted")
    except wire.WireError as e:
        eq("corrupt.reason", e.reason, "bad_crc")
    print("PASS: %d datagrams, %d field comparisons, decoder = %s" % (len(packets), checked, wire.__file__))


if __name__ == "__main__":
    main()
