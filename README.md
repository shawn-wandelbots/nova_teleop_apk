# Nova_teleop (PICO 4 Ultra Enterprise headset app)

Tracking front end for teleoperating a humanoid robot from a PICO 4 Ultra Enterprise headset with
two controllers and PICO motion trackers. The operator works by line of sight: the app shows
**passthrough** (the real world) with one small status square, reads head, controller and
full-body tracking through OpenXR and streams it over UDP. It shows no virtual scene and no robot
video.

The app is **only a sensor**. It never invents button presses, grip values or joints. When it has
nothing trustworthy to send it sends nothing; the robot side treats silence as loss of input.

The robot-side receiver lives in the companion repository `nova_teleop_bridge`. The datagram
format is its `docs/WIRE_FORMAT.md` ("NTB1", version 1), unchanged.

**Status: builds, host-tested, NOT yet run on a headset.** Everything that needs the device is
listed under [Not verified on the device](#not-verified-on-the-device).

## Layout

```
app/
  build.gradle                 Android application module (NativeActivity, arm64-v8a only)
  src/main/AndroidManifest.xml
  src/main/cpp/
    main.cpp                   OpenXR session, passthrough, tracking, status square, logging
    android_util.cpp/.h        JNI: intent extras, external files dir
    sender.cpp/.h              UDP sender thread (POSIX only)
    config.cpp/.h              config file / key=value parser (plain C++)
    wire.cpp/.h                NTB1 packer (plain C++, no Android/OpenXR dependency)
    log.h, CMakeLists.txt
tests/host/                    host test: g++ build of wire/config/sender + Python reference decoder
docs/                          research: device capabilities, feasibility, XRoboToolkit conventions
build.gradle, settings.gradle, gradle.properties, gradlew, gradle/wrapper/
```

## Build

Needs JDK 17, Android SDK platform 34, build-tools 34.0.0, NDK 23.2.8568313, CMake 3.22.1 (AGP
8.1.4, Gradle wrapper 8.5). The Khronos OpenXR loader and headers come from Maven Central
(`org.khronos.openxr:openxr_loader_for_android:1.1.65`, Apache-2.0) through prefab; no PICO SDK is
used.

```
./gradlew --no-daemon assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk   (debug-signed, about 2.8 MB)
```

Package `com.novateleop.app`, label "Nova Teleop", min SDK 29, target SDK 34, ABI `arm64-v8a`.
Permissions: `INTERNET` plus the two OpenXR runtime-broker permissions merged from the loader AAR.

## Host test (no headset)

```
tests/host/run.sh [path/to/nova_teleop_bridge]     # default: ../nova_teleop_bridge
```

Compiles `wire.cpp`, `config.cpp` and `sender.cpp` with the host `g++`, writes five sample
datagrams (with and without body, controllers present/missing, nothing valid), then decodes them
with the bridge's Python reference decoder `teleop_common/wire.py` and compares every field
exactly, including a byte-for-byte re-pack. It also runs the sender thread over loopback
(127.0.0.1, ephemeral port) to check sequence numbers, the stale cut-off and the send gate.

## Install and run

```
adb install -r app/build/outputs/apk/debug/app-debug.apk

# start with settings given on the command line (-S force-stops a running instance first, which
# is required: extras are only read at start-up)
adb shell am start -S -n com.novateleop.app/android.app.NativeActivity \
    --es robot_ip 192.168.1.20 --ei robot_port 39500

adb logcat -s nova_teleop          # everything the app reports, INFO level
adb shell am force-stop com.novateleop.app
```

On the robot, the bridge's `--sender-ip` must now be the **headset's** address.

## Configuration

Precedence: built-in defaults, then the config file, then intent extras. There is no in-headset
UI. The app reads its settings once at start-up.

Config file (`key = value`, `#` comments), pushed with adb:

```
adb shell mkdir -p /sdcard/Android/data/com.novateleop.app/files
adb push nova_teleop.conf /sdcard/Android/data/com.novateleop.app/files/nova_teleop.conf
```

```
# nova_teleop.conf
robot_ip = 192.168.1.20
robot_port = 39500
rate_hz = 100
passthrough = auto
keep_running_unworn = true
```

| Key | Extra | Default | Meaning |
|---|---|---|---|
| `robot_ip` | `--es robot_ip` | *(none)* | IPv4 address of the robot bridge. **Without it the app never sends.** |
| `robot_port` | `--ei robot_port` | 39500 | UDP port. 25618, 25619, 15000 and 51000 are refused. |
| `rate_hz` | `--ei` / `--ef rate_hz` | 100 | Datagrams per second (1..500). |
| `passthrough` | `--es passthrough` | `auto` | `alpha_blend`, `fb`, `off`, or `auto` (see below). |
| `keep_running_unworn` | `--ez keep_running_unworn` | `true` | `false`: stop sending while the headset reports "not worn". |
| `stale_ms` | `--ei stale_ms` | 100 | Go silent when the newest tracking sample is older than this. |
| `pose_time` | `--es pose_time` | `now` | `now`: poses for the current instant; `display`: predicted display time. |
| `body_require_tracked` | `--ez body_require_tracked` | `false` | Also require `allJointPosesTracked` before sending body joints. |
| `reference_space` | `--es reference_space` | `auto` | `auto` (LOCAL_FLOOR, else STAGE, else LOCAL), `local_floor`, `stage`, `local`. |

A value that cannot be parsed, an unknown key or a forbidden port is a configuration error: the
app logs it, shows the red square and does not send.

## What the operator sees

Passthrough and one small square, head-locked, about 11 degrees below the centre of view:

| Colour | Meaning |
|---|---|
| grey | not sending (no `robot_ip`, no fresh tracking sample, or not worn with `keep_running_unworn = false`) |
| green | sending, body joints included |
| yellow | sending, without body joints |
| red | error (OpenXR call failed or configuration invalid); sending stopped until the app is restarted |

## Design

**Graphics:** OpenGL ES 3 (`XR_KHR_opengl_es_enable`) on a pbuffer EGL context. The eye buffers
only hold a transparent clear and the square (drawn with scissored clears, no shaders), at half the
recommended resolution.

**Passthrough**, switchable with `passthrough`:

- `alpha_blend`: `xrEndFrame` with `XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND` and a projection layer
  whose alpha is 0 everywhere except the square. `XR_FB_passthrough` is not even enabled.
- `fb`: `XR_FB_passthrough`. A passthrough object and a reconstruction layer are created and
  started, and the layer is submitted underneath the same transparent projection layer with blend
  mode OPAQUE.
- `auto` (default): `alpha_blend` if the runtime lists ALPHA_BLEND (this headset does), else `fb`,
  else `off`. If a requested mode is unavailable or its set-up fails the other one is used and the
  log says so.

**Reference space:** all poses are located in one base space: LOCAL_FLOOR (`XR_EXT_local_floor`)
if offered, else STAGE, else LOCAL. The choice is logged; NTB1 has no field for it. The frame is
OpenXR's: right-handed, +X right, +Y up, -Z forward, metres, quaternion `x y z w`. That is the
same axis convention as the "XRoboToolkit frame" NTB1 asks for, so poses are sent untransformed.
The **origin differs**: XRoboToolkit uses the head position at app start, LOCAL_FLOOR puts y = 0 on
the floor. Set `reference_space = local` to reproduce the XRoboToolkit origin.

**Controllers:** one action set, both hands as sub-action paths. Suggested bindings:

| Action | Binding (left / right) | NTB1 field |
|---|---|---|
| grip pose | `input/grip/pose` | controller pose |
| trigger | `input/trigger/value` | `trigger` |
| squeeze | `input/squeeze/value` | `grip` |
| thumbstick | `input/thumbstick` | `axis_x`, `axis_y` |
| thumbstick click | `input/thumbstick/click` | buttons bit 0 |
| key one | `input/x/click` / `input/a/click` | buttons bit 1 |
| key two | `input/y/click` / `input/b/click` | buttons bit 2 |
| menu | `input/menu/click` (left only on PICO 4 / Ultra) | none, logged only |

Profiles, in the order suggested: `/interaction_profiles/bytedance/pico_ultra_controller_bd`
(only if `XR_BD_ultra_controller_interaction` is offered), `.../bytedance/pico4_controller` and
`.../bytedance/pico_neo3_controller` (`XR_BD_controller_interaction`),
`/interaction_profiles/oculus/touch_controller`, and `/interaction_profiles/khr/simple_controller`
(pose and menu only). The active profile per hand is logged whenever it changes. The aim pose is
not read: NTB1 has no room for it.

A controller's flag (LEFT / RIGHT) is set only when its grip pose is valid **and tracked** and
every input that goes into the datagram is active. Otherwise the flag is clear, the pose is
identity and the inputs are zero, and the receiver ignores them. With `khr/simple_controller` the
flags therefore never get set, because that profile has no trigger, squeeze or stick.

**Body tracking** (`XR_BD_body_tracking`): used only if the runtime lists the extension and the
system reports `supportsBodyTracking`. A tracker for `XR_BODY_JOINT_SET_FULL_BODY_JOINTS_BD` is
created (retried every 2 s while that fails) and all 24 joints are located every frame in the base
space. Mapping to NTB1: body joint *i* = `XrBodyJointBD` *i* (0 pelvis, 1/2 hips, 3 spine1, 4/5
knees, 6 spine2, 7/8 ankles, 9 spine3, 10/11 feet, 12 neck, 13/14 collars, 15 head, 16/17
shoulders, 18/19 elbows, 20/21 wrists, 22/23 hands; left before right), which is the XRoboToolkit
order. Each joint is `x y z qx qy qz qw` as returned by the runtime, untransformed. NTB1 has no
per-joint validity, so the body block is sent only when the locate call succeeds and **all 24**
joints have both position and orientation valid; otherwise the datagram goes out without the BODY
flag (160 bytes). Without the extension the app runs the same way, permanently without body.

**Sending:** a dedicated thread sends at a fixed rate (default 100 Hz) using the newest sample
from the frame loop. Reasons: the robot-side watchdog gets a steady rate that does not depend on
the display refresh rate (72 or 90 Hz), and a slow network call can never stall the frame loop.
Stale data stays detectable: `t_sdk_ns` is the headset wall clock at which the sample was read, so
a repeated sample carries the same `t_sdk_ns` under a new `seq`; and if no new sample arrives for
`stale_ms` (frame loop stalled, session stopped) the thread stops sending entirely. `seq` starts
at 1 and counts datagrams, `session` is random per app start, `t_send_ns` is the wall clock at
packing. Samples containing NaN or infinity are not sent.

**Safety behaviour:**

- No `robot_ip`: nothing is ever sent.
- Session stopping, lost or exiting, app closed: sending stops. No "release" datagram is invented.
- Any failed OpenXR call in the frame loop (frame timing, action sync, pose or input queries),
  session or instance loss: sending stops, the square turns red, and it stays that way until the
  app is restarted. A failed body-joint query is the one exception: body data is optional in NTB1,
  so the datagram is sent without it and the failure is logged.
- Headset not worn: see below.

## Headset off the face

- `FLAG_KEEP_SCREEN_ON` is set on the activity window.
- `XR_EXT_user_presence` events are logged ("headset WORN / NOT WORN") and shown in the
  once-per-second status line.
- While the runtime keeps the session running the app keeps calling `xrWaitFrame` / `xrEndFrame`
  and keeps sampling and sending, also when the runtime says nothing needs to be rendered.
  Controller inputs are only available while the session is focused; without focus the controller
  flags are clear and head (and body) data continue.
- If the runtime stops the session when the headset is taken off, the app stops sending. An app
  cannot prevent that.
- With `keep_running_unworn = false` the app stops sending as soon as presence is "not worn".

## Logging

Tag `nova_teleop`, INFO. At start: runtime name and version, system name, every extension offered,
blend modes, passthrough mode, reference space, body-tracking availability, target address. On
change: session state, interaction profiles, presence, menu button. Once per second, for example:

```
stat: send 100.0 Hz (total 1200, repeats 330, stale ticks 0, nan 0, errors 0) | samples 72.0 Hz |
head 72/72 L 72/72 R 72/72 | body on valid 72/72 (all-tracked 72, invalid joints 0) |
presence worn | session FOCUSED
```

## Not verified on the device

Nothing below could be checked without the headset. Suggested order:

1. The app starts as an immersive app and the log shows runtime, extensions and a session reaching
   FOCUSED.
2. Passthrough is visible with `passthrough = alpha_blend`; then try `passthrough = fb`.
3. The status square is visible, comfortable to look past, and stable (the projection layer is
   submitted in VIEW space).
4. The config file is readable from `/sdcard/Android/data/com.novateleop.app/files/` and intent
   extras override it.
5. Which reference space is chosen and where its origin and floor are; behaviour on recentre.
6. Which interaction profile becomes active; trigger, squeeze, stick and button values and signs;
   whether both controllers report "tracked" (the flags need it).
7. Grip pose versus the controller pose the bridge's transform was written for (XRoboToolkit's
   pose may differ from the OpenXR grip pose by a fixed rotation/offset).
8. Datagrams arrive at the bridge and pass its checks; measured rate and `repeats`.
9. Headset off the face: presence events, session state, whether frames and tracking continue,
   and whether head tracking stays "tracked" while it hangs around the neck.
10. After the OS update: `XR_BD_body_tracking` is listed, `supportsBodyTracking` is true, tracker
    creation succeeds, joint validity flags and `allJointPosesTracked` behave sensibly, and joints
    are in the base space with the expected axes. Whether the PICO manifest entry
    `PICO.swift.feature` is needed, and whether an uncalibrated tracker set yields invalid joints
    rather than plausible-looking ones.
11. `pose_time = now` works (it relies on `XR_KHR_convert_timespec_time`); compare with `display`.

## Research documents

- `docs/DEVICE_CAPABILITIES.md`: what this headset's runtime reports.
- `docs/APK_FEASIBILITY.md`: build routes compared, toolchain, licences.
- `docs/XROBOTOOLKIT_CONVENTIONS.md`: frames and data layout of XRoboToolkit, the reference for
  the wire format's conventions.
