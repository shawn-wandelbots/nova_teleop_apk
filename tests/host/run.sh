#!/usr/bin/env bash
# Host test (no headset, no Android toolchain): builds the dependency-free C++ sources with g++,
# writes sample NTB1 datagrams and verifies them with the bridge's Python reference decoder.
#   tests/host/run.sh [path to nova_teleop_bridge]     (default: ../nova_teleop_bridge next to this repo)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
bridge="${1:-$repo/../nova_teleop_bridge}"
src="$repo/app/src/main/cpp"
out="$here/out"
mkdir -p "$out"
g++ -std=c++17 -O1 -Wall -Wextra -Werror -pthread -I"$src" \
    "$here/wire_test.cpp" "$src/wire.cpp" "$src/config.cpp" "$src/sender.cpp" -o "$out/wire_test"
"$out/wire_test" "$out"
python3 "$here/verify_packets.py" "$out" "$bridge"
