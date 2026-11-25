# Wandelbots NOVA Teleop (PICO 4 Ultra Enterprise headset app)

Tracking front end for teleoperating a humanoid robot from a PICO 4 Ultra Enterprise headset with
two controllers and PICO motion trackers. The operator works by line of sight: the app shows
**passthrough** (the real world) with one small status square, reads head, controller and
full-body tracking through OpenXR and streams it over UDP. It shows no virtual scene and no robot
video.

The app is **only a sensor**. It never invents button presses, grip values or joints. When it has
nothing trustworthy to send it sends nothing; the robot side treats silence as loss of input.

The robot-side receiver lives in the companion repository `nova_teleop_bridge`. The datagram
format is its `docs/WIRE_FORMAT.md` ("NTB1", version 1), unchanged. Robots are found with the
discovery protocol in its `docs/DISCOVERY.md` ("NTD1", version 1).

The app has **one icon**. It opens a 2D **setup panel** (robot address, "Find robots",
connection check, a few settings); "Start teleop" there starts the immersive passthrough view.

**Status: builds, host-tested; the setup panel and discovery have NOT been run on a headset.**
Everything that needs the device is listed under
[Not verified on the device](#not-verified-on-the-device).

## Layout

```
app/
  build.gradle                 Android application module (NativeActivity, arm64-v8a only)
  src/main/AndroidManifest.xml
  src/main/java/com/novateleop/app/
    SetupActivity.java         setup panel (launcher entry): address, discovery, check, start
    TeleopActivity.java        immersive activity: NativeActivity subclass, restarts on new settings
    WifiNet.java               headset's own IPv4 address / prefix (no SSID, no location permission)
  src/main/java/com/novateleop/discovery/   pure Java, no android.* imports, host-tested
    DiscoveryScanner.java      LLMNR + NTD1 scan, connection check (java.net only)
    LlmnrCodec.java            LLMNR query builder / response parser
    ProbeCodec.java, BridgeInfo.java, MiniJson.java   NTD1 probe / reply
    TeleopSettings.java        the settings file shared with the native code
    NetUtil.java, RobotEntry.java
  src/main/res/
    values/colors.xml          ALL colours (Wandelbots NOVA design tokens, Zero Gravity dark)
    values/dimens.xml          ALL sizes (radius / spacing tokens, headset text sizes)
    values/strings.xml         ALL texts;  values/styles.xml  theme and widget styles
    values/config.xml          LLMNR host names (`hdu`), scan timing
    font/inter_variable.ttf    Inter (SIL OFL 1.1, licence in licenses/Inter-OFL-1.1.txt)
    layout/, drawable/, color/
  src/main/cpp/
    main.cpp                   OpenXR session, passthrough, tracking, status square, logging
    android_util.cpp/.h        JNI: intent extras, external files dir
    sender.cpp/.h              UDP sender thread (POSIX only)
    config.cpp/.h              config file / key=value parser (plain C++)
    wire.cpp/.h                NTB1 packer (plain C++, no Android/OpenXR dependency)
    log.h, CMakeLists.txt
tests/host/                    host tests: Java discovery tests (incl. loopback against the Python
                               bridge), g++ build of wire/config/sender + Python reference decoder
licenses/                      third-party licences that must travel with the app (Inter font)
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
# -> app/build/outputs/apk/debug/app-debug.apk   (debug-signed, about 3.9 MB)
```

Package `com.novateleop.app`, label "Wandelbots NOVA Teleop", min SDK 29, target SDK 34, ABI
`arm64-v8a`. The Java part uses framework classes only (no AndroidX, no Kotlin, no new
dependencies). Permissions: `INTERNET`; for discovery `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`
and `CHANGE_WIFI_MULTICAST_STATE` (all install-time, no prompt; the location permission is not
requested, so the SSID is never read); plus the two OpenXR runtime-broker permissions merged from
the loader AAR.

## Host test (no headset)

```
tests/host/run.sh [path/to/nova_teleop_bridge]     # default: ../nova_teleop_bridge
```

Needs `javac`/`java` (any JDK 8+; `JAVA_HOME` is used if set), `g++` and `python3`, and a bridge
checkout that has `robot/discovery.py`. Loopback only, UDP ports 39600 and above.

1. **Java discovery test** (`tests/host/java/DiscoveryHostTest.java`, plain `javac`, no Android
   SDK and no test framework): compiles the `com.novateleop.discovery` package with `--release 8`,
   then checks the LLMNR query bytes and the response parser (compression pointers, several
   records, truncation, pointer loops, random garbage), the NTD1 probe/reply codec, the JSON
   reader and the settings file. Finally it starts the bridge's **real Python program**
   (`robot/teleop_bridge.py --dry-run` on loopback) and lets the Java scanner find it: the Java
   probe is answered by the Python responder, a fake LLMNR responder plays the robot's operating
   system, and the results must merge into one entry.
2. **C++ / wire test**, as before; it additionally checks that `config.cpp` reads the settings
   file written by the Java side in step 1.

Compiles `wire.cpp`, `config.cpp` and `sender.cpp` with the host `g++`, writes five sample
datagrams (with and without body, controllers present/missing, nothing valid), then decodes them
with the bridge's Python reference decoder `teleop_common/wire.py` and compares every field
exactly, including a byte-for-byte re-pack. It also runs the sender thread over loopback
(127.0.0.1, ephemeral port) to check sequence numbers, the stale cut-off and the send gate.

## Install and run

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**In the headset:** open "Wandelbots NOVA Teleop" from the app library. See
[Setup screen](#setup-screen).

**With adb** (unchanged in spirit; note the activity is now `.TeleopActivity`, a thin
`NativeActivity` subclass, no longer `android.app.NativeActivity`):

```
# immersive view directly, settings on the command line (-S force-stops a running instance first)
adb shell am start -S -n com.novateleop.app/.TeleopActivity \
    --es robot_ip 192.168.1.20 --ei robot_port 39500

adb shell am start -n com.novateleop.app/.SetupActivity      # the setup panel
adb logcat -s nova_teleop          # everything the app reports, INFO level
adb shell am force-stop com.novateleop.app
```

On the robot, the bridge's `--sender-ip` must be the **headset's** address (shown on the setup
screen as "Headset address"), or be left out so the bridge locks onto the first valid sender.

## Setup screen

A flat panel in the PICO home environment, operated with the controller pointer and the system
keyboard. Top to bottom:

* **Safety line** (always visible, does not scroll): the app only sends tracking data; the robot
  moves only if the robot-side bridge is started in publishing mode.
* **Robot address and port.** Pre-filled with the values used last. The address must be a dotted
  IPv4 address; the port must be 1..65535 and not 25618, 25619, 15000 or 51000.
* **Check connection.** Sends the discovery probe to the entered address and reports "Bridge is
  answering (dry-run)", "… (publishing)" or "No answer from a teleop bridge at this address". It
  is information only and never blocks starting.
* **Headset address**: the headset's own IPv4 address, prefix length and interface.
* **Find robots.** Runs once automatically when the screen opens, and on the button. Each entry
  shows the address, how it was found ("AgiBot name query (hdu)" and/or "Teleop bridge reply")
  and, when a bridge answered, model, short id, bridge version, data port and whether the bridge
  is in dry-run or publishing mode. Tapping an entry fills the address (and the port, if the
  bridge reported one); it does not start anything. With no result the panel says so and asks:
  same Wi-Fi? bridge running?
* **Advanced** (collapsed): send rate (`rate_hz`), passthrough mode (`passthrough`: auto /
  alpha_blend / fb), keep running when the headset is not worn (`keep_running_unworn`), and the
  discovery port (`discovery_port`, default 39501).
* **Start teleop.** Validates the fields, stores them, and starts the immersive view with them.
  Without a valid address nothing is started, and so nothing is ever sent.

**Getting back to the panel.** The immersive view runs on top of the panel in the same task.
When it ends (you quit it from the PICO menu, or the runtime ends the session) the panel is
shown again. If the system only pauses it (home button, system menu), resuming the app returns
to the immersive view; to change settings, quit the app from the PICO menu and open it again
from the app library — the icon opens the setup panel. If "Start teleop" is pressed while an
older immersive instance is still alive with other settings, that instance is shut down
(sending stops) and a new one is started with the new settings.

### Discovery: behaviour and limits

"Find robots" uses two mechanisms for about 2 seconds and merges the results by address:

1. **LLMNR name query** (RFC 4795) for `hdu`, the default hostname of the AgiBot head computer:
   a multicast query to 224.0.0.252:5355 on the Wi-Fi interface (sent twice). All answers are
   collected, several robots may answer. This finds a robot whose bridge is not running. The
   names are the list `discovery_llmnr_names` in `res/values/config.xml`.
2. **NTD1 bridge probe** (protocol: `docs/DISCOVERY.md` in `nova_teleop_bridge`): a 16-byte UDP
   datagram to the subnet broadcast address, to 255.255.255.255, to the address in the address
   field and to every host that answered the name query, on the discovery port (39501). A bridge
   replies with model, a 4-character robot id, its data port and its mode.

A Wi-Fi multicast lock is held while a scan runs. Nothing that is found starts teleop or sends
tracking data; a reply is only shown.

Limits:

* Multicast and broadcast stay within one network segment, and **client isolation** (guest
  Wi-Fi, many enterprise access points) blocks both. Typing the address still works, and so does
  the connection check if unicast between clients is allowed.
* **LLMNR may be disabled** on a network or on a robot image; then only robots with a running
  bridge are listed.
* **Every AgiBot head computer answers to `hdu`.** With several robots the list has several
  entries; when their bridges run, model and id tell them apart, otherwise only the address does.
* Replies are not authenticated. A wrong entry can only put a wrong address on the screen; the
  operator chooses, and the bridge's own rules (sender lock, validation, dry-run default) decide
  what the robot does.
* The listed address is the one the answer came from. The robot's address changes with DHCP: scan
  again instead of trusting an old value.

### Look and branding

The product name is the text wordmark "Wandelbots NOVA Teleop"; there is no logo asset. Colours
are in `app/src/main/res/values/colors.xml` only, copied from `@wandelbots/design-tokens`
(nova-design-system, Zero Gravity dark theme) under semantic names (`nova_background`,
`nova_surface`, `nova_primary`, `nova_on_primary`, `nova_text`, `nova_text_muted`, `nova_error`,
`nova_success`, …). The tokens belong to the design department: do not invent or override values
locally, re-copy the file's values when the design system changes. Radius and spacing tokens and
the text sizes are in `dimens.xml` (body text 18–20 sp, buttons 64–72 dp high, for reading in a
headset), texts in `strings.xml`.

The font is **Inter** (`res/font/inter_variable.ttf`), Copyright the Inter Project Authors,
licensed under the SIL Open Font License 1.1. The licence text is in
`licenses/Inter-OFL-1.1.txt` and must stay with the font.

## Configuration

The immersive activity reads its settings once, at start-up. **Precedence, lowest to highest:**

1. built-in defaults;
2. the **stored settings** written by the setup screen on "Start teleop":
   `nova_teleop_settings.conf` in the app's internal files directory
   (`/data/data/com.novateleop.app/files/`). This is the one place both activities read: the
   setup screen pre-fills its fields from it, the native code parses the same file;
3. the **adb config file** `/sdcard/Android/data/com.novateleop.app/files/nova_teleop.conf`
   (optional, as before);
4. **intent extras**. "Start teleop" passes the values on the panel (`robot_ip`, `robot_port`,
   `rate_hz`, `passthrough`, `keep_running_unworn`) as extras, and so does `adb shell am start`.

Consequences: what is on the setup panel always wins when teleop is started from the panel
(the panel says so when an adb config file exists; that file's other keys, e.g. `stale_ms`,
still apply). Started with adb without extras, the adb config file overrides the stored settings,
exactly as it overrode the defaults before.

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
| `discovery_port` | *(none)* | 39501 | NTD1 discovery port used by the setup screen (1024..65535). Not used by the sender. |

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

- No `robot_ip`: nothing is ever sent. The setup screen does not start teleop without a valid one.
- Discovery (setup screen only) sends name queries and 16-byte probes, never tracking data, and
  never to ports 25618, 25619, 15000 or 51000. A discovery answer never starts sending.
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

Setup panel and discovery (new):

* **S1. The icon opens the setup panel as a 2D panel.** The manifest keeps the application-level
  PICO meta-data `pvr.app.type = vr` (needed by the immersive activity; the PICO SDK sources in
  the reference material only ever set it on `<application>` and say nothing about a 2D launcher
  activity in such an app), makes `.SetupActivity` the only `LAUNCHER` activity and leaves
  `.TeleopActivity` with `MAIN` + `org.khronos.openxr.intent.category.IMMERSIVE_HMD`. If the
  panel comes up black or head-locked, try in this order: (a) move the `pvr.app.type` meta-data
  from `<application>` into the `.TeleopActivity` element; (b) put the `LAUNCHER` category back
  on `.TeleopActivity` and open the panel with
  `adb shell am start -n com.novateleop.app/.SetupActivity`.
* **S2. "Start teleop" opens the immersive view** (session reaches FOCUSED, passthrough visible)
  when it is started from a 2D activity of the same app rather than by the launcher.
* **S3. Returning:** quitting the immersive view shows the panel again; what the home button does
  (pause or quit); pressing "Start teleop" again with a changed address really uses the new
  address (log line `config: intent extra robot_ip=…`).
* **S4. Pointer and keyboard:** fields, buttons, radio buttons and the switch react to the
  controller pointer (hover highlight included); the system keyboard offers digits and "." for the
  address; the panel is legible at its default distance and scrolls.
* **S5. "Headset address"** shows the Wi-Fi address and prefix (ConnectivityManager on PICO OS).
* **S6. LLMNR on the headset:** the robot (`hdu`) is listed while its bridge is not running.
  Depends on multicast send on the Wi-Fi interface and the multicast lock.
* **S7. NTD1 on the headset:** with the bridge running the entry shows model, id, port and mode;
  broadcast (subnet and 255.255.255.255) leaves the headset; "Check connection" works.
* **S8. Stored settings:** values survive an app restart; the log of the immersive activity shows
  `config: read stored settings …/files/nova_teleop_settings.conf`.
* **S9. Inter font** renders, including the weights set with `fontVariationSettings`.

Immersive view (as before):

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
