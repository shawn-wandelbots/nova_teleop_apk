# XRoboToolkit data conventions (source-verified reference)

Purpose: exact conventions of the data returned by `xrobotoolkit_sdk` (PICO headset + 2 controllers + PICO motion
trackers) so the conversion to the AgiBot A3 Ultra frame can be written before the headset is connected.

Method: source code read only (nothing built, run or installed). Every statement is tagged
**[V]** = VERIFIED-IN-SOURCE (file:line given) or **[U]** = UNCERTAIN (with the live check that would settle it).

Clones (Ubuntu PC, `~/nova_teleop/research/`, ~1.4 GB total):

| Dir | Repo | Commit read |
|---|---|---|
| `XRoboToolkit-PC-Service-Pybind/` | XR-Robotics/XRoboToolkit-PC-Service-Pybind | `8941e1d` |
| `XRoboToolkit-PC-Service/` | XR-Robotics/XRoboToolkit-PC-Service | `85bac4d` (same commit the pybind vendors its `.so` from, `vendor/README.md:5`) |
| `XRoboToolkit-Teleop-Sample-Python/` | XR-Robotics/XRoboToolkit-Teleop-Sample-Python | `79e5cb8` |
| `XRoboToolkit-Unity-Client/` (sparse: `Assets/Scripts`, `Assets/InteractionTools/Scripts`, PICO SDK `Runtime/Scripts`, README) | XR-Robotics/XRoboToolkit-Unity-Client | `cdc5316` (HEAD) and tag `v1.1.1` = `9f775b5` |
| `GR00T-WholeBodyControl/` (no checkout) + `gr00t_extract/` (4 extracted files) | NVlabs/GR00T-WholeBodyControl | `1e1ec4f` |

Abbreviations for paths: `PYB` = `XRoboToolkit-PC-Service-Pybind/bindings/py_bindings.cpp`,
`TD` = `XRoboToolkit-Unity-Client/Assets/Scripts/TrackingData.cs`,
`PXR` = `XRoboToolkit-Unity-Client/PICO Unity Integration SDK/Runtime/Scripts`,
`SVC` = `XRoboToolkit-PC-Service/RoboticsService`,
`NV` = `gr00t_extract/pico_manager_thread_server.py` (= `gear_sonic/scripts/pico_manager_thread_server.py`).

Important version note [V]: `TrackingData.cs` and the bundled PICO SDK (`PXR_Plugin.cs`, `PXR_Input.cs`) are
byte-identical between the released APK tag `v1.1.1` and HEAD (`git diff --stat v1.1.1 HEAD` lists only `Main.cs`,
`TcpHandler.cs`, `UIOperate.cs`). So the pose conventions below apply to the v1.1.1 APK as well. [U] for APKs older than
v1.1.1 (not diffed).

---

## 0. Headline answers

* **All poses the Python SDK returns are in ONE frame: PICO native tracking space, RIGHT-handed, +X right, +Y up,
  +Z backward (toward the user); forward is −Z. Metres. Quaternion order (qx, qy, qz, qw). Orientations are
  world/tracking-space (not parent-relative).** The README's "left-handed" label on controller/hand poses is wrong
  as far as the source shows; "Z in" means "+Z points toward the viewer".
* Robot frame (X fwd, Y left, Z up) = `R · p` with `R = [[0,0,-1],[-1,0,0],[0,1,0]]`
  i.e. **x_r = −z, y_r = −x, z_r = y**; quaternion **(qx_r,qy_r,qz_r,qw_r) = (−qz, −qx, qy, qw)**.
* The pipeline does no coordinate conversion anywhere after the headset: PC service and pybind pass the strings through.
* Body "velocity"/"acceleration" getters do NOT contain what their names say (see §3.4).

---

## 1. Python SDK API (`import xrobotoolkit_sdk as xrt`)

Module is a hand-written CPython extension `xrobotoolkit_sdk._core` re-exported by
`src/xrobotoolkit_sdk/__init__.py:23`. All getters take no arguments, never block, and return plain Python
`list`/`float`/`bool`/`int`/`str` (not numpy; `toPython`, PYB:512-538). Values are the last sample parsed from the
service callback, copied under a mutex. Method table: PYB:631-679.

### 1.1 Lifecycle

| Call | Behaviour | Ref |
|---|---|---|
| `xrt.init() -> None` | Calls `PXREAInit(NULL, cb, PXREAFullMask)`. **Non-blocking**: creates a gRPC channel to `127.0.0.1:60061` and starts a background thread that polls `SendBeat` (500 ms deadline) and, once the service answers, opens a server-stream. `PXREAInit` always returns 0, so `init()` **does not fail if the service is not running** - it just never delivers data. Prints "server connect"/"device found" to stdout from the callback. | PYB:277-281; SVC/PXREARobotSDK/PXREARobotSDK.cpp:298-312, 216-271 |
| `xrt.close() -> None` | `PXREADeinit()`: stops/joins the threads (can block up to ~0.5 s + stream cancel). Calling it without a prior `init()` dereferences a null `g_pClient` (crash). | PYB:283-285; PXREARobotSDK.cpp:314-323 |

Needs the PC service on localhost? **By default yes** [V]: client address is
`PXREAGetSDKClientConfig("Client","connectAddr","127.0.0.1")` / `connectPort` `60061`, read from a file
`PXREASetting.ini` **in the current working directory** (PXREARobotSDK.cpp:289-302); the service's gRPC server listens on
`Service/listenAddr` default `127.0.0.1`, `Service/listenPort` default `60061` from `setting.ini`
(SVC/PXREAGRPCServer/PXREAGRPCServer.cpp:8-10, insecure credentials :139). So a remote client is possible only by
editing both ini files; [U] untested.

Before the first packet every getter returns zeros / `False` / empty (globals are zero-initialised, PYB:20-63) - an
all-zero quaternion is NOT a valid rotation; check for it (NVIDIA does: `pico_streamer.py:201-203`).

### 1.2 Poses (7 floats `[x, y, z, qx, qy, qz, qw]`, metres + unit quaternion scalar-LAST)

Element order is fixed by the headset string builder `GetPoseStr` = `x,y,z,rx,ry,rz,rw` (TD:435-447) and parsed
verbatim by `stringToPoseArray` (PYB:76-85).

| Function | Return | Source JSON key | Ref |
|---|---|---|---|
| `get_headset_pose()` | `list[float]` len 7 | `Head.pose` | PYB:155-160, 636 |
| `get_left_controller_pose()` | len 7 | `Controller.left.pose` | PYB:125-129, 634 |
| `get_right_controller_pose()` | len 7 | `Controller.right.pose` | PYB:140-144, 635 |
| `get_left_hand_tracking_state()` / `get_right_hand_tracking_state()` | `list[list[float]]` 26x7 | `Hand.leftHand.HandJointLocations[i].p` | PYB:166-188, 652-653 |
| `get_left_hand_is_active()` / `get_right_hand_is_active()` | `int` (0 low / 1 high quality) | `isActive` | PYB:654-655 |
| `get_body_joints_pose()` | 24x7 | `Body.joints[i].p` | PYB:199-209, 659 |
| `get_motion_tracker_pose()` | Nx7, N = `num_motion_data_available()` <= 3 | `Motion.joints[i].p` | PYB:232-249, 444-451, 667 |

(Teleop sample docstring says hand state is "27 x 7" - wrong, it is 26, `xr_client.py:80` vs PYB:24.)

### 1.3 Body / tracker extras

| Function | Return | Actual content (see §3.4) | Ref |
|---|---|---|---|
| `is_body_data_available()` | `bool` | Latches `True` on the first Body packet and is **never reset** - not a liveness flag | PYB:227, 409-412 |
| `get_body_joints_velocity()` | 24x6 | JSON `va` = documented `[vx,vy,vz,wx,wy,wz]`, **actually `[vx,vy,vz, ax,ay,az]`** | PYB:212-214; TD:296-299 |
| `get_body_joints_acceleration()` | 24x6 | JSON `wva` = documented `[ax,ay,az,wax,way,waz]`, **actually `[wx,wy,wz, αx,αy,αz]`** | PYB:217-219; TD:300-304 |
| `get_body_joints_timestamp()` | `list[int]` len 24 | per-joint `t` = `localPose.TimeStamp` ("IMU timestamp") | PYB:222-224; TD:289 |
| `get_body_timestamp_ns()` | `int` | reads `Body.timeStampNs`, which the app **never writes** -> stays 0 | PYB:195-197; TD:246-311 |
| `num_motion_data_available()` | `int` 0..3 | number of trackers in the last `Motion` packet | PYB:241, 439-442 |
| `get_motion_tracker_velocity()` | Nx6 | `va` = `[linVel xyz, angVel xyz]` (names correct here) | PYB:252-254; TD:222-226 |
| `get_motion_tracker_acceleration()` | Nx6 | `wva` = `[linAcc xyz, angAcc xyz]` | PYB:257-259; TD:227-231 |
| `get_motion_tracker_serial_numbers()` | `list[str]` | `sn` per tracker | PYB:261-263 |
| `get_motion_timestamp_ns()` | `int` | `Motion.timeStampNs`, also never written by the app -> 0 | PYB:236-238; TD:162-243 |
| `get_time_stamp_ns()` | `int` | top-level `timeStampNs`: **headset** UTC clock, ms resolution x 1e6 (`Utils.GetCurrentTimestamp`), set once per packet. This is the only usable freshness/dt signal. | PYB:162-165; TD:155-156; `Assets/Scripts/Utils.cs:12-17` |

Units for tracker velocities per PICO SDK comments (`PXR/Features/PXR_MotionTracking.cs:776-783`): linear "Unit:
millimeter", angular "Unit: meter" (sic) - [U], treat as unknown until measured.

### 1.4 Controller inputs - see §4.

### 1.5 Sending to the headset

`device_control_json(dev_id: str, json_str: str) -> int` and `send_bytes_to_device(dev_id: str, data: bytes) -> int`
(PYB:674-677); return 0 or raise `RuntimeError`. Not needed for tracking.

---

## 2. Coordinate frames as returned by the Python SDK

### 2.1 No conversion after the headset [V]

* PC service forwards the device JSON string untouched (`deviceStateJson` -> `PXREADevStateJson.stateJson`,
  PXREARobotSDK.cpp:156-166).
* pybind only does `json::parse` + `std::stod` per comma-separated field (PYB:117-272).
So the frame is decided entirely in `TrackingData.cs` + the PICO Unity SDK.

### 2.2 What the headset app sends, stream by stream [V]

| Stream | Code path | Conversion applied | Result |
|---|---|---|---|
| Head | `PXR_System.GetPredictedMainSensorStateNew` -> native `Pxr_GetPredictedMainSensorState2` -> `sensorState.pose` copied component-wise | none (TD:71-74, 381-389; PXR/PXR_Plugin.cs:3761-3766). Source comment at TD:70: "Right-handed coordinate system: X right, Y up, Z in" | native RH |
| Controllers | `PXR_Input.GetControllerPredictPosition/Rotation` -> native `Pxr_GetControllerTrackingState` -> `localControllerPose.pose` copied component-wise | none (TD:316-335; PXR/Features/PXR_Input.cs:242-276 - no z flip in this SDK version 3.1.2) | native RH |
| Hands | `PXR_HandTracking.GetJointLocations` -> `Posef.Position/Orientation` raw fields | none (TD:428-429). The SDK's own Unity conversion is `ToVector3(){z=-z}` / `ToQuat(){z=-z,w=-w}` (PXR/Features/PXR_HandTracking.cs:62-78) and the app does NOT call it | native RH |
| Motion trackers (object-tracking mode) | `PXR_MotionTracking.GetMotionTrackerLocations` -> `locations.localLocation.pose` raw (`localLocation` = "in the same reference frame as the HMD", PXR_MotionTracking.cs:809) | none (TD:212-214) | native RH |
| Body (24 joints) | `PXR_MotionTracking.GetBodyTrackingData` -> `roleDatas[i].localPose` | **two flips that cancel**: the SDK wrapper converts native->Unity (`PosZ=-PosZ; RotQz=-RotQz; RotQw=-RotQw`, PXR/PXR_Plugin.cs:5526-5528), then the app undoes it (`-PosZ`, `-RotQz`, `-RotQw`, TD:278-285) | native RH |

Why "native" = right-handed, −Z forward: everywhere the PICO SDK turns native data into Unity (left-handed, +Z
forward) data it negates z and (qz, qw) - e.g. PXR_Plugin.cs:1861-1881 (`ToQuatFlippedZ`/`ToVector3FlippedZ`),
:5526-5528, :6237-6238, :6728-6729; PXR_HandTracking.cs:62-78. That is exactly the RH(−Z fwd) <-> LH(+Z fwd) mirror.

### 2.3 Resolution of the README contradiction

PC-Service `README.md:350` says "Right-handed coordinate system (X right, Y up, Z in)" for head; `:379` and `:414`
say "left-handed, X right, Y up, Z in" for controller and hand joints; `:423` says the data's "z-axis follows the
z-in direction, same as controller pose and head pose" in contrast to Unity (z out).

Source verdict [V]: head, controller, hand, tracker and body all use the same native frame; none is mirrored
relative to another. "left-handed" at README:379/414 is a documentation error. Independent confirmation [V]: both
consumers apply a **proper rotation (det = +1)** and conjugate the quaternion with it, which is only valid for a
right-handed source: Teleop sample `geometry.py:4-10` + `base_teleop_controller.py:93-101`; NVIDIA
`pico_streamer.py:10-16, 206-208` and `NV:191-197`. (NVIDIA's docstring at NV:183-185 says "Unity (Y-up,
left-handed) ... Z-forward", but its matrix `Q` has det +1 - the comment is inaccurate, the code is consistent with
RH.)

Residual [U] (cannot be proven without the closed native library): the sign of native Z. Evidence for "+Z =
backward" is strong (SDK flips, OpenXR convention, `R_HEADSET_TO_WORLD` mapping world-forward to −z). **Live check
(2 minutes, controllers only):** print `get_right_controller_pose()[:3]` and
1. raise the controller -> **y must increase**;
2. move it to your right -> **x must increase**;
3. push it forward (away from you, in the direction you faced at app start) -> **z must DECREASE**;
4. roll the wrist clockwise seen from behind (thumb toward the right) -> rotation about −Z -> for a small roll **qz
   goes negative** (qw > 0);
5. yaw to the left (counter-clockwise from above) -> **qy positive**.
Repeat 1-3 with `get_body_joints_pose()[20]`/`[21]` (wrists) to confirm body data is in the same frame, and check
that left wrist x < right wrist x when facing the start direction.

### 2.4 Frame summary

| Property | Value | Tag |
|---|---|---|
| Handedness | right-handed | [V] §2.2-2.3 |
| Axes | +X right, +Y up, +Z backward (forward = −Z), relative to the heading at app start / last recenter | [V] by SDK flips; sign [U] until live check |
| Units | metres (PICO/Unity native; hand/body/controller floats printed with "R") | [V] no scaling anywhere in TD/PYB; unit itself is PICO convention |
| Quaternion | `(qx, qy, qz, qw)` scalar-last, rotation of the device/joint frame expressed in tracking space | [V] TD:435-447 |
| Orientation local or world | world (tracking space) for all streams. Body: PICO's field is called `localPose` ("The bone's local transform", PXR_MotionTracking.cs:667) but it is tracking-space, not parent-relative: NVIDIA treats them as `global_quats` and derives parent-relative rotations itself (`NV:561-583`), and uses joint 0 position as root translation | [V] by consumer usage |
| Origin | Unity scene requests **Device** tracking origin (`Assets/Main.unity:5806 m_RequestedTrackingOriginMode: 1`, `stageMode: 0` in `Assets/Resources/PXR_ProjectSetting.asset:30`); README:350 says "origin is set as the head position when the application starts". So expect y ~ 0 at initial head height and the floor at y ~ −(eye height). | [U] - verify: stand still, read `get_headset_pose()[1]` (expect ~0) and ankle joints 7/8 y (expect ~ −1.5); also whether a PICO "recenter" (long-press Home) moves the origin |
| Body-joint local axes at rest | Joint frame is aligned with the world frame when standing facing −Z: joint x = body right, y = up, z = back. Derived from NVIDIA: `global_rots * R_y(180°)` to reach SMPL's x-left/z-forward joint frames (NV:569-570) and root offset `R_z(−90°)` after `Q` (NV:160-167) | [V] derivation from NV code; [U] not measured |
| Controller local axes | PICO controller pose: −Z along the controller pointing direction, +Y up, +X right (grip-style pose). Not stated in source; both sample consumers use only relative rotations (delta from grip-press reference), which hides it | [U] - verify: hold controller level pointing forward -> quaternion ~ identity? |

---

## 3. Body tracking

### 3.1 Joints [V]

24 joints, index = `BodyTrackerRole` (PXR/PXR_Plugin.cs:1431-1456; same list in pybind `README.md:166-170` and
`examples/example_body_tracking.py:41-46`):

| i | name | i | name | i | name | i | name |
|---|---|---|---|---|---|---|---|
| 0 | Pelvis (root) | 6 | Spine2 | 12 | Neck | 18 | Left_Elbow |
| 1 | Left_Hip | 7 | Left_Ankle | 13 | Left_Collar | 19 | Right_Elbow |
| 2 | Right_Hip | 8 | Right_Ankle | 14 | Right_Collar | 20 | Left_Wrist |
| 3 | Spine1 | 9 | Spine3 | 15 | Head | 21 | Right_Wrist |
| 4 | Left_Knee | 10 | Left_Foot | 16 | Left_Shoulder | 22 | Left_Hand |
| 5 | Right_Knee | 11 | Right_Foot | 17 | Right_Shoulder | 23 | Right_Hand |

Same topology/order as SMPL. Parent table used by NVIDIA (NV:1273-1299, first 24 entries):
`[-1,0,0,0,1,2,3,4,5,6,7,8,9,9,9,12,13,14,16,17,18,19,20,22]` - note the last entry (joint 23 -> parent 22) differs
from standard SMPL (23 -> 21); that is their list as written. Standard SMPL parents:
`[-1,0,0,0,1,2,3,4,5,6,7,8,9,9,9,12,13,14,16,17,18,19,20,21]`.
NVIDIA's 3-point extraction calls joints 22/23 "L-Wrist/R-Wrist" and uses joint 12 (Neck) instead of 15 (Head)
"more stable" (NV:201-222).

"Bone" semantics per README:479: a joint's rotation is the pose of the bone from that joint toward its child (e.g.
lower-leg orientation is stored in the Knee joint).

### 3.2 Positions

World/tracking-space positions per joint, same frame as headset (README:476 "Same world coordinate system as the
headset data"; §2.4). [V] by usage, origin height [U].

### 3.3 Modes are exclusive [V]

The app has ONE dropdown "PICO Motion Tracker - Mode": `None=0 / Body=1 / Motion=2` (TD:457-462,
`UI/UIOperate.cs:205-251`).
* **Body ("Full body")**: sends `Body` (24 joints, inferred skeleton). Raw tracker poses are NOT sent
  (`TrackNum`/PC shows 0 trackers - Unity README Q&A :509-511).
* **Motion (object tracking)**: sends `Motion` = raw 6-DoF pose of each paired tracker (max 3 in pybind, PYB:39-44,
  241), keyed by serial number. No skeleton.
You cannot get both at once from this app.

### 3.4 Velocity / acceleration fields [V] (bug-level detail)

Body, `TD:290-306`:
```
va  = velo[0..2] , acce[0..2]      -> exposed as get_body_joints_velocity()
wva = wvelo[0..2], wacce[0..2]     -> exposed as get_body_joints_acceleration()
```
So linear velocity AND linear acceleration are in the "velocity" list; angular velocity AND angular acceleration are
in the "acceleration" list. README:531-532 and the pybind docstrings describe a different layout.
Further caveats:
* The SDK wrapper negates index **[3]** of 3-element fixed arrays (`velo[3]`, `acce[3]`, `wvelo[3]`, `wacce[3]`,
  PXR_Plugin.cs:5529-5532; the older API used `[2]`, :4669-4672). With contiguous fields this flips the sign of
  `acce[0]`, `wvelo[0]`, `wacce[0]` and leaves `velo` un-mirrored; the app does not undo it. Net effect: the x
  component of body acceleration / angular velocity / angular acceleration probably has the wrong sign relative to
  the pose frame. [U] (depends on struct layout) - **do not trust these fields; finite-difference the poses**.
* `GetBodyTrackingData` is called with a default-constructed `BodyTrackingGetDataInfo` (TD:123-126): `displayTime =
  0`, `flags = 0` (`PXR_BODY_NONE`; `PXR_BODY_VELO_ACC = 1<<2` is NOT requested, PXR_MotionTracking.cs:628-640).
  [U] whether the runtime fills velocities at all without the flag - check if they are non-zero live.
* Units of body velo/acce: not documented in source. [U]

### 3.5 Trackers required and placement

* PC-Service README:459: "requires additional Pico Swift devices (at least two) and proper adaptation and
  calibration in the Pico headset"; README:463 "Each time the headset is activated, calibration is required." [V
  (doc)]
* App: selecting Body calls `CheckMotionTrackerModeAndNumber(BodyTracking, MotionTrackerNum.TWO)` when the system is
  not already in body-tracking mode (UIOperate.cs:212-218); SDK doc says the number is ignored for body mode
  (PXR_MotionTracking.cs:1362-1367). If the check fails: "Tracker exception, please connect to calibrate tracker!"
  (UIOperate.cs:233-241). [V]
* Placement: PICO calibration expects trackers on the **lower legs/ankles** ("When a user has a glance at the PICO
  Motion Tracker on their lower legs, calibration is completed", PXR_MotionTracking.cs:1230-1231). NVIDIA uses
  exactly 2, on the ankles, indicator light facing up (`vr_teleop_setup.md` "Required Hardware", Step 1). [V (doc)]
* **Third (waist) tracker**: nothing in any of the five repos configures or mentions a waist tracker for body
  mode. Whether the PICO runtime uses a 3rd tracker to improve the pelvis estimate is a PICO-firmware question. [U]
  - check in the PICO "Motion Tracker" system app whether 3-tracker body tracking is offered; otherwise the waist
  tracker is only usable in Motion (object) mode, which disables the skeleton.
* Accuracy mode: checkbox "HighAccuracy" -> `BTM_FULL_BODY_HIGH`, else `BTM_FULL_BODY_LOW`
  (UIOperate.cs:417-424). For the official tracker both return joints 0..23 (PXR_MotionTracking.cs:543-555). Bone
  lengths are passed as an all-zero struct = defaults (UIOperate.cs:402).

### 3.6 Calibration flow

1. Pair trackers in the PICO system "Motion Tracker" app; turn off Safeguard in Developer settings (NVIDIA
   `vr_teleop_setup.md` Step 1).
2. System calibration (PICO app, not XRoboToolkit): headset on the eyes, press "Calibrate"; sequence 1 stand
   straight with controllers at your sides, sequence 2 look down at the foot trackers until the headset cameras see
   them (NVIDIA doc "Motion Tracker Calibration").
3. In XRoboToolkit choose "Full body" in the tracker dropdown; the app calls `StartBodyTracking(mode, boneLength)`
   (UIOperate.cs:424) and shows "Start BodyTracking <ret>".
4. Each frame the app sends `Body` **only if** `PXR_Input.GetMotionTrackerCalibState == 1` and the mode is
   `BodyTracking` (TD:110-131). Not calibrated -> the `Body` key is simply absent (and `is_body_data_available()`
   stays at its previous value).
The app itself never launches calibration (`StartMotionTrackerCalibApp` is not called anywhere in `Assets/`). [V]
NVIDIA additionally does its own robot-side calibration pose (A+B+X+Y), unrelated to PICO's.

### 3.7 Update rate

One tracking JSON is produced per Unity `Update()` while "Send" is on, only if fewer than 2 messages are waiting
(`Network/TcpHandler.cs:256-265`), so the rate = headset render rate (PICO 4 default 72 Hz, 90 Hz if enabled; the app
sets no rate itself; `Application.targetFrameRate = 72` is editor-only, PXR/PXR_Manager.cs:333-336). README claims
"Pose Data Channel: 90Hz" (Unity README:450). The UI "FPS" field shows the measured send rate
(`UI/FPSDisplay.cs`). NVIDIA polls as fast as possible, de-duplicates on `get_time_stamp_ns()` and resamples to 50 Hz
(NV:838-847, 2170). [V for mechanism; actual Hz U - measure dt of `get_time_stamp_ns()`; note its 1 ms resolution]
Whether the body solver itself updates every frame: [U].

---

## 4. Controller inputs

Read on the headset with Unity `CommonUsages` (TD:340-358), forwarded unchanged.

| Physical control | JSON key | Python getter | Type / range | Ref |
|---|---|---|---|---|
| Left stick | `left.axisX/axisY` | `get_left_axis()` -> `[x, y]` | floats −1..1 (Unity `primary2DAxis`: +x right, +y up/forward) | PYB:133-134, 645 |
| Right stick | `right.axisX/axisY` | `get_right_axis()` -> `[x, y]` | −1..1 | PYB:148-149, 646 |
| Left / right stick click | `axisClick` | `get_left_axis_click()`, `get_right_axis_click()` | bool | PYB:643-644 |
| Left / right index trigger | `trigger` | `get_left_trigger()`, `get_right_trigger()` | float 0..1 | PYB:637, 639 |
| Left / right grip (side) | `grip` | `get_left_grip()`, `get_right_grip()` | float 0..1 (sample treats > 0.9 as "held", `base_teleop_controller.py:190`) | PYB:638, 640 |
| X (left lower face button) | `left.primaryButton` | `get_X_button()` | bool | PYB:647 |
| Y (left upper) | `left.secondaryButton` | `get_Y_button()` | bool | PYB:649 |
| A (right lower) | `right.primaryButton` | `get_A_button()` | bool | PYB:648 |
| B (right upper) | `right.secondaryButton` | `get_B_button()` | bool | PYB:650 |
| Left menu button | `left.menuButton` | `get_left_menu_button()` | bool | PYB:641 |
| Right "menu" = screenshot/record button (README:385) | `right.menuButton` | `get_right_menu_button()` | bool | PYB:642 |

Ranges are Unity XR conventions, not asserted in the source [U - trivially checked live]. No touch/capacitive, no
thumb-rest, no Home button, no battery, no haptics in the stream.

Reserved in-app uses to avoid in your own mapping: **A** toggles "Send" on/off when "Switch w/ A Button" is ticked
(UIOperate.cs:451-457, README:25); **B** switches the remote-camera view mode when a camera window is open
(README:85). Other top-level JSON fields not exposed by pybind: `Input` (0 head / 1 controller / 2 hand active),
`predictTime`, `appState.focus`, `Head.status` (TD:62-66, 157-158, 390).

---

## 5. Network

```
PICO app --TCP 63901--> RoboticsServiceProcess (PC) --gRPC 127.0.0.1:60061 server-stream--> libPXREARobotSDK.so in your Python process
PC ---UDP broadcast 29888 (every 5 s, payload = PC IPv4)---> PICO app (discovery)
```

* Headset -> PC: **TCP**, port **63901** (`TcpHandler.cs:20`; server `listen(QHostAddress::Any, 63901)`,
  SVC/DeviceConnectionManager/Manage/Manage_global.h:13, tcpserverworker.cpp:66). `NoDelay = true`, send timeout 15
  s, receive timeout 25 s (TcpHandler.cs:96-100). Frame: `0x3F | cmd(1) | len(u32 LE) | payload | timestamp(8) |
  0xA5`; tracking uses cmd `0x6D` with payload `{"functionName":"Tracking","value":"<json string>"}`
  (TcpHandler.cs:418-422, `Network/NetCMD.cs`).
* Pointing the headset at the PC, two ways [V]:
  1. Discovery: the service broadcasts its IPv4 to `a.b.c.255:29888` every 5 s for every local interface
     (tcpserverworker.cpp:120-146, Manage_global.h:15-16); the app listens on UDP 29888 and pops up an IP list to
     click (`Assets/InteractionTools/Scripts/UIUdpReceiver.cs:11-52`). Assumes a /24 broadcast address.
  2. Manual: main panel "PC Service: ... [Enter]" opens `IpInputDialog`; IPv4 is validated, saved to PlayerPrefs
     and restored next time (`UI/IpInputDialog.cs:27-56`, UIOperate.cs:136-149). "Reconnect" button re-dials.
  Status "WORKING" = TCP connected.
* Keep-alive: headset heartbeat every 10 s (TcpHandler.cs:272-276); service drops a device with no heartbeat for >
  20 s, checked every 20 s (tcpserverworker.cpp onCheckConnection, Manage_global.h:18); headset auto-reconnects
  every 2 s after a close/error (TcpHandler.cs:280-293).
* Rate: §3.7 (one packet per rendered frame, queue depth max 2 - under back-pressure the app **skips sampling**, it
  does not queue stale frames).
* Packet loss / latency: transport is TCP, so no loss or reordering but head-of-line blocking on bad Wi-Fi shows up
  as bursts/stalls. The Unity README's "Network Fault Tolerance: 3 retries + FEC", "Pose Data Packet Size: 56
  bytes/frame", "End-to-End Latency ~100 ms" (README:466-472) refer to the video path / are not reflected in the
  tracking code (tracking is multi-kB JSON over TCP). [U as claims]. NVIDIA: "teleoperation performance is heavily
  dependent on network quality" (`vr_teleop_setup.md`).
* Hard size limit [V]: the SDK copies each state JSON into `char stateJson[16352]` with `strncpy`
  (`PXREARobotSDK.h:59`, PXREARobotSDK.cpp:35, 162). A message longer than that is truncated -> pybind prints
  "JSON parsing error" and drops the frame (PYB:270-272). Body (24 joints with p/va/wva) + both hands (52 joints) +
  escaping may approach this. Recommendation: with Body on, keep **Hand off**. [U - size not measured]
* Timestamps: `get_time_stamp_ns()` is the headset wall clock (not synchronised to the PC). There is no latency
  field; the only latency probe is the `timeTest` echo (TcpHandler.cs:202-205), not exposed in pybind.
* Service start [V (docs/scripts)]: install the `.deb` (needs `sudo dpkg -i`, installs to
  `/opt/apps/roboticsservice`), run `/opt/apps/roboticsservice/runService.sh` (Unity README:51-53;
  `SVC/Package/debPack/runService.sh` sets `LD_LIBRARY_PATH` and runs `./RoboticsServiceProcess &`). Only one
  instance may run (PC-Service README:11). Unity README Q&A: on Linux "Run the 3D application first and then run the
  Headset App" if connection fails. Firewall must allow TCP 63901 in and UDP 29888 out. [U] whether the `.deb`
  contents can run unpacked without root (`dpkg -x`) - not tested (nothing was installed).

---

## 6. Passthrough, consumer PICO 4, wearing the headset

* Passthrough: always on, no toggle. `PXR_Manager.EnableVideoSeeThrough = true` in `Main.Awake` and on resume
  (`Assets/Scripts/Main.cs:16, 67`), `videoSeeThrough: 1` in `PXR_ProjectSetting.asset:31`. No UI control toggles it
  (grep for `SeeThrough` in `Assets/` hits only those two lines). [V] It is turned off only implicitly when a
  panoramic remote-video skybox is shown.
* `PXR_Enterprise.OpenVSTCamera()` is also called on enable/resume (Main.cs:41, 71) - that is the enterprise camera
  **capture** API (for recording/streaming headset cameras), separate from see-through; README:72, :512-514 say
  camera capture "requires special approval through Pico's enterprise service".
* Consumer PICO 4 [V for code paths, U for runtime]: there is **no device/enterprise gate on tracking**.
  `UIOperate.Awake` sets `SetDeviceSN("TestDevice")` with the comment "Bypass getting sn via enterprise service to
  enable data transport" before trying `InitEnterpriseService` (UIOperate.cs:74-78); the real SN is only filled in
  if the enterprise bind succeeds (:156-168; README:12 "SN ... only functional with Pico 4 Ultra enterprise
  version"). Enterprise-only calls are commented as no-ops elsewhere ("Closing the security fence is only effective
  on B-end devices", Main.cs:17-18; USB-tethering toggle hidden unless bound, UIOperate.cs:72-73, 161-162).
  `Utils.IsPico4U()` is used only by the camera UI (UICameraCtrl.cs:1213, UICameraCtrlPC.cs:125). Body tracking uses
  the normal `PXR_MotionTracking` API. NVIDIA's guide lists "PICO 4 / PICO 4 Pro headset" with APK v1.1.1 as the
  required hardware, i.e. it works on non-Ultra consumer units.
  Consequences on a consumer unit: every headset reports SN "TestDevice" (two headsets on one service would
  collide); the guardian/safety boundary cannot be disabled by the app (NVIDIA: turn "Safeguard" off in Developer
  settings manually).
  [U] one per-frame call is an enterprise API: `PXR_Enterprise.GetPredictedDisplayTime()` (TD:62) feeds the
  controller prediction time; behaviour on a consumer unit (returns 0?) is not visible in source. Unity README Q&A
  "No entitlement info" -> "Connect the headset to public internet and run it" (first launch needs internet).
* Not wearing the headset on the face [V (NVIDIA doc), nothing in XR-Robotics repos]: `vr_teleop_setup.md`:
  "Once calibrated, wear the PICO headset around your forehead (ensuring PICO faces forward to continue detecting
  motion trackers)"; calibration itself is done "over your eyes". Implications from source: the app keeps sending
  only while it is the running app (`runInBackground: 1` in ProjectSettings, `appState.focus` is reported);
  nothing in `Assets/Scripts` handles the proximity sensor/sleep [U - the headset may sleep when it thinks it is
  not worn; cover the proximity sensor or disable auto-sleep in PICO settings; verify live]. With the headset on
  the forehead the Head joint/headset pose is offset and pitched relative to the eyes, and the cameras must still
  see controllers and foot trackers (NVIDIA: tight trousers, trackers visible).

---

## 7. Transforms to a right-handed Z-up frame

Notation: S = SDK frame (x right, y up, z back). Target W = (X forward, Y left, Z up).

### 7.1 XRoboToolkit-Teleop-Sample-Python [V]

`xrobotoolkit_teleop/utils/geometry.py:4-10`
```
R_HEADSET_TO_WORLD = [[ 0, 0,-1],
                      [-1, 0, 0],
                      [ 0, 1, 0]]        det = +1
```
`common/base_teleop_controller.py:85-111`:
```
p_W = R @ p_S                              ->  X_W = -z_S,  Y_W = -x_S,  Z_W = +y_S
q_S reordered to (w,x,y,z);  q_W = q_R * q_S * conj(q_R)     (== R_W = R @ R_S @ R^T)
                                           ->  (qx,qy,qz,qw)_W = (-qz_S, -qx_S, qy_S, qw_S)
```
Then **relative** control only: on grip > 0.9 the controller pose and the robot EE pose are latched;
`delta_xyz = (p_W - p_W_ref) * scale_factor` (default scale 1.5 in the scripts, 1.0 for G1),
`delta_rot = angle_axis(q_W * q_W_ref^-1)` (world-frame/left delta, geometry.py:53-73) and
`target = (ee_ref_xyz + delta_xyz, exp(delta_rot) * ee_ref_quat)` (geometry.py:112-124). Motion trackers: position
only, `R @ p`, same latch-and-delta (base_teleop_controller.py:255-270). Head (Dynamixel neck): raw headset
quaternion, `euler_from_matrix(R, "rzxy")` -> yaw = euler[2] (about S-Y), pitch = euler[1] (about S-X), no frame
change (`hardware/dynamixel_head_controller.py:91-96`). No use of body joints in this repo.
Robot "world" yaw is whatever the operator faced at headset start; no heading alignment.

### 7.2 NVIDIA GR00T-WholeBodyControl [V]

(a) `decoupled_wbc/control/teleop/streamers/pico_streamer.py:10-16, 197-235` (controllers, old stack): the **same**
`R_HEADSET_TO_WORLD`; applied to both controller and headset poses (`R p`, `R Rot R^T`), then wrist pose is made
head-relative and yaw-compensated: `p = Rz(-yaw_head) (p_ctrl - p_head)`, `Rot = Rz(-yaw_head) Rot_ctrl`. All-zero
quaternions replaced by identity.

(b) `gear_sonic/scripts/pico_manager_thread_server.py` (body joints, SONIC):

3-point path, `NV:170-198`:
```
Q = [[-1, 0, 0],
     [ 0, 0, 1],
     [ 0, 1, 0]]                           det = +1
p_Q = Q @ p_S                              ->  X = -x_S (left),  Y = +z_S (back),  Z = +y_S (up)
Rot_Q = Q @ Rot_S @ Q^T                    ->  (qx,qy,qz,qw)_Q = (-qx_S, qz_S, qy_S, qw_S)
```
i.e. `Q = Rz(-90°) · R_HEADSET_TO_WORLD` - a Z-up right-handed frame yawed −90° w.r.t. the sample's (X=left,
Y=back instead of X=fwd, Y=left). The yaw is then absorbed by per-joint **post-multiplied** offsets (NV:160-167):
```
Root(0) : Rz(-90°)                         -> body frame x fwd, y left, z up
L-wrist(22): Rx(+90°)        R-wrist(23): extrinsic xyz [-90°, 0, 180°]        Neck(12): Rz(-90°)
```
and everything is expressed **relative to the pelvis**: `p_rel = Rot_root^-1 (p - p_root)`, `Rot_rel = Rot_root^-1
Rot_joint` (NV:288-305). Output rows L-wrist, R-wrist, neck as `[x,y,z,qw,qx,qy,qz]` (scalar-FIRST). A further
operator calibration (neck inverse, wrist offsets vs robot FK) follows (NV:1098-1200).

SMPL path, `NV:561-586` + `gear_sonic/isaac_utils/rotations.py:704-719` (`gr00t_extract/rotations.py`):
```
global_quats = body[:, [6,3,4,5]]                    # SDK xyzw -> wxyz, treated as WORLD rotations, no axis change
global_rots  = global_rots * R_y(180°)               # joint frame (x right, z back) -> SMPL joint frame (x left, z fwd)
local_rot[i] = global_rots[parent[i]]^-1 * global_rots[i];  local_rot[0] = global_rots[0]
pose_aa = rotvec(local_rots);  body_pose = pose_aa[1:], global_orient = pose_aa[0], transl = positions[0] (raw S coords)
global_orient <- R_x(+90°) * global_orient           # smpl_root_ytoz_up: Y-up -> Z-up (z_new = y_S, y_new = -z_S = forward, x_new = x_S = right)
joints = SMPL forward kinematics(body_pose, global_orient)      # positions come from the SMPL model, NOT from PICO positions
global_orient <- global_orient * conj([0.5,0.5,0.5,0.5] wxyz)   # remove_smpl_base_rot
smpl_joints_local = global_orient^-1 applied to joints
```
So NVIDIA uses PICO joint **rotations** only (re-posed on a canonical SMPL skeleton -> independent of operator size
and of the tracking origin), plus pelvis position as translation.

### 7.3 Differences

| | Teleop-Sample-Python | NVIDIA (SONIC body path) |
|---|---|---|
| Matrix | `R`: X=−z, Y=−x, Z=y (X fwd, Y left, Z up) | `Q`: X=−x, Y=z, Z=y (X left, Y back, Z up) = `Rz(−90°)·R`; SMPL path instead uses `Rx(+90°)` (X right, Y fwd, Z up) |
| Handedness assumption | RH source (det +1) | RH source (det +1) despite "left-handed" in the docstring |
| Data used | controller (+ tracker) poses, headset for neck | 24 body joints (rotations), controller buttons/sticks/trigger/grip; controller poses only in old `pico_streamer` |
| Reference | delta from pose latched at grip press, world-aligned | pelvis-relative (3-pt) / SMPL-local, then robot-side calibration |
| Scale | `scale_factor` 1.0-1.5 on translation | none on 3-pt positions; SMPL FK removes operator scale |
| Quaternion out | (w,x,y,z) | (w,x,y,z) |
| Joint-frame fixes | none (deltas) | per-joint offsets / `R_y(180°)` / SMPL base rotation |

### 7.4 Recommended conversion for the A3 (derived, RH Z-up, X fwd, Y left)

```python
import numpy as np
R = np.array([[0, 0, -1], [-1, 0, 0], [0, 1, 0]], float)
def sdk_pose_to_zup(p7):                      # p7 = [x,y,z,qx,qy,qz,qw] from any xrt pose getter
    x, y, z, qx, qy, qz, qw = p7
    return np.array([-z, -x, y]), np.array([-qz, -qx, qy, qw])   # position, quaternion (x,y,z,w)
```
After this the world frame is X fwd / Y left / Z up and, because the quaternion is conjugated by the same
rotation, each device/joint local frame is relabelled the same way: new local (X,Y,Z) = old local (-z, -x, y), so a
joint whose SDK quaternion is identity has local X = forward, Y = left, Z = up. If you prefer NVIDIA's convention use `Q` and the offsets
above. Heading zero = direction faced at app start; subtract pelvis/headset yaw at engage time. Reject all-zero
quaternions, and use `get_time_stamp_ns()` changes for staleness.

---

## 8. Licenses [V - LICENSE files read]

| Repo | License | Notes |
|---|---|---|
| XRoboToolkit-PC-Service-Pybind | MIT, (c) 2025 XR Robotics (`LICENSE`) | vendors prebuilt `libPXREARobotSDK.so` + nlohmann/json (MIT) |
| XRoboToolkit-PC-Service | Apache License 2.0 (`LICENSE`) | bundles Qt6, gRPC, OpenSSL binaries under their own licenses |
| XRoboToolkit-Teleop-Sample-Python | MIT, (c) 2025 XR Robotics (`LICENSE`) | robot assets carry their own licenses (e.g. `assets/shadow_hand/LICENSE`, `assets/universal_robots_ur5e/LICENSE`) |
| XRoboToolkit-Unity-Client | MIT, (c) 2025 XR Robotics (`LICENSE.txt`) with the added note "depends on the package PICO Integration, which is governed by its own license" | bundled `PICO Unity Integration SDK/LICENSE.md`: proprietary, "(c) 2015-2022 PICO Technology ... reproduction ... strictly forbidden unless prior written permission" - relevant only if you rebuild/redistribute the APK |
| NVlabs/GR00T-WholeBodyControl | Dual (`LICENSE`): source code Apache 2.0 ((c) 2026 NVIDIA); model weights NVIDIA Open Model License | it also vendors the PC-service `.deb`s and an older pybind copy |

---

## 9. Open items (all [U]) and the live test that closes each

1. Sign of Z / forward and axis labels -> controller raise/right/forward test in §2.3 (expect y+, x+, z−).
2. Origin height (eye-level vs floor) and effect of PICO recenter -> headset y at rest; ankle-joint y.
3. Controller local axes at identity quaternion -> hold level pointing forward, read quaternion.
4. Body joint rest orientation (identity when standing facing start direction?) -> read pelvis quaternion in
   T/A-pose.
5. Body velocity/acceleration: filled at all? units? x-sign defect (§3.4) -> compare with finite differences.
6. Whether a 3rd (waist) tracker is accepted/used in Full-body mode, or only in Motion mode (which disables the
   skeleton) -> PICO Motion Tracker app + `num_motion_data_available()`.
7. Real update rate (72 vs 90 Hz) and body-solver rate -> histogram of `get_time_stamp_ns()` deltas.
8. JSON size vs the 16352-byte SDK buffer with Body (+Hand) enabled -> watch for "JSON parsing error" on stdout.
9. Consumer PICO 4: `PXR_Enterprise.GetPredictedDisplayTime()` behaviour, headset sleeping when worn on the
   forehead (proximity sensor), "TestDevice" SN.
10. Remote SDK client (Python on a different host than the service) via `PXREASetting.ini`/`setting.ini`.
11. Running the service without `sudo dpkg -i` (system-wide install is what upstream documents).
12. Tracker velocity units ("millimeter"/"meter" per SDK comments).
