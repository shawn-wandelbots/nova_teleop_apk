#!/usr/bin/env bash
# Host tests (no headset, no Android SDK):
#   1. Java: discovery codecs (LLMNR, NTD1), settings file, and a loopback scan in which the
#      Java probe is answered by the bridge's real Python responder (needs javac/java, JDK 8+).
#   2. C++: builds the dependency-free sources with g++, writes sample NTB1 datagrams and
#      verifies them with the bridge's Python reference decoder; also checks that config.cpp
#      reads the settings file written by the Java side.
#   tests/host/run.sh [path to nova_teleop_bridge]     (default: ../nova_teleop_bridge next to this repo)
# Loopback only, UDP ports >= 39600.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
bridge="$(cd "${1:-$repo/../nova_teleop_bridge}" && pwd)"
src="$repo/app/src/main/cpp"
jsrc="$repo/app/src/main/java/com/novateleop/discovery"
out="$here/out"
rm -rf "$out/classes"
mkdir -p "$out/classes"

if [ ! -f "$bridge/robot/discovery.py" ]; then
    echo "run.sh: $bridge has no robot/discovery.py (bridge copy too old for the discovery cross-check)" >&2
    exit 1
fi
javabin="${JAVA_HOME:+$JAVA_HOME/bin/}"
# The pure-Java discovery package must compile without the Android SDK on the class path.
"${javabin}javac" -Xlint:all -Xlint:-options -Werror --release 8 -d "$out/classes" \
    "$jsrc"/*.java "$here/java/DiscoveryHostTest.java" "$here/java/SessionHostTest.java" "$here/java/OperatorHostTest.java"
"${javabin}java" -cp "$out/classes" DiscoveryHostTest "$out" "$bridge"
"${javabin}java" -cp "$out/classes" SessionHostTest
"${javabin}java" -cp "$out/classes" OperatorHostTest

g++ -std=c++17 -O1 -Wall -Wextra -Werror -pthread -I"$src" \
    "$here/wire_test.cpp" "$src/wire.cpp" "$src/config.cpp" "$src/sender.cpp" -o "$out/wire_test"
"$out/wire_test" "$out"
python3 "$here/verify_packets.py" "$out" "$bridge"
