# Nova_teleop APK for PICO 4 (consumer) - feasibility and toolchain status

Date: 2026-11-26. Scope: command-line-only build on Ubuntu 22.04 x86_64, no sudo, everything under `~/nova_teleop/android/`.
No app code was written. No licence was knowingly accepted, no account created, no login performed (one caveat in section 0).

Evidence tags used throughout:
- **[V]** verified by me (downloaded, ran, or read in source/binary).
- **[D]** stated by vendor documentation or a third party; not checked on hardware.
- **[?]** could not verify.

Nothing in this study was run on a headset. Every statement about what the PICO 4 runtime actually does is [D] or [?] until Milestone 1 below is done.

---

## 0. Things the owner should know first

1. **Out-of-scope write (my mistake).** The newest Google `commandlinetools-linux-16111833` (cmdline-tools 23.0) no longer ships the classic Java `sdkmanager`; `sdkmanager` is a shim for a new `android` CLI. Running `sdkmanager --version`, `android --help` and `android sdk --help` made that CLI self-install into the PC home directory, outside the allowed folder [V]:
   - `~/.android/bin/android-cli` (79 MB), `~/.android/cli/bundles/...` (bundled JRE), `~/.android/cli/analytics/metrics/spool/*.bproto` (2 spooled metric files), `~/.android/cli/last_update_check`, `~/.android/cli/tos_displayed` (content `1`), `~/.android/analytics.settings` (`"hasOptedIn":false`). About 340 MB in total.
   - `tos_displayed=1` means the CLI recorded that it showed a terms notice. I typed no acceptance and saw no prompt in the captured output (only a deprecation warning), but I cannot tell you what legal weight Google attaches to that flag. [?] whether any metric was uploaded (opt-in flag is false; files are still in the spool).
   - I did **not** delete these files (outside my folder; your call). Cleanup, if wanted: `rm -rf ~/.android/cli ~/.android/bin ~/.android/analytics.settings` (leaves the pre-existing `adbkey`/`adb.5037` alone).
   - I removed cmdline-tools 23.0 from my folder and replaced it with cmdline-tools 19.0 (classic Java `sdkmanager`), run with `ANDROID_USER_HOME`/`GRADLE_USER_HOME` redirected into `~/nova_teleop/android/home/`. Re-checked: no further writes outside the folder [V].
2. **Research clone touched.** `~/nova_teleop/research/XRoboToolkit-Unity-Client` is a sparse checkout. One `git grep HEAD` of mine triggered git's background auto-pack in that repo before I killed it. No working-tree file changed; `.git` object packing may have. After that I used my own clone under `~/nova_teleop/android/refs/`.

---

## 1. Routes to a PICO app without the Unity editor

### Route 1: native OpenXR (C/C++, NDK, Gradle)
- PICO's runtime is an OpenXR runtime. Two ways to reach it:
  - **Khronos OpenXR SDK + standard Android loader.** PICO docs: "Starting from device system version 5.9.0, you can use the official OpenXR-SDK, including header files and the Android loader ... from Khronos Group" [D] (native release notes, note dated 2024-06-10). Khronos sources are Apache-2.0, no login [V]; cloned at `refs/OpenXR-SDK` (headers, API 1.1.65) and `refs/OpenXR-SDK-Source` (includes `src/tests/hello_xr`). The loader is also on Maven Central as `org.khronos.openxr:openxr_loader_for_android:1.1.65` [V metadata].
  - **PICO OpenXR SDK 3.0.0** (native; released 2025-04-22; needs PICO OS 5.13.0+, JDK 17+, AGP 8.4.0) [D]. Contains PICO headers, the "PICO Loader" (superset of the Khronos loader) and samples `basicdemo` and `securemrdemo` under `/OpenXR_Native_SDK/Samples`. Download is from `https://developer.picoxr.com/resources/` (SDK section). The page carries a terms dialog with an "Agree" button (`resources_sdk_terms_agree`) pointing at the SDK licence [V in page source]. **Not downloaded - licence gate.** [?] whether a login is also required; the SDK list is loaded dynamically and I did not click through.
- There is **no native OpenXR SDK repo in the `Pico-Developer` GitHub org** [V: listed all 66 repos]. The org has Unity/Unreal SDKs and samples only. (`PICO-Unity-OpenXR-SDK` 1.4.1 there does contain prebuilt `libopenxr_loader.so` and `libopenxr_pico.so`, but under PICO's proprietary notice, see below.)
- PICO docs say PICO-exclusive extensions are "not available" when using the standard Khronos loader [D]. Their own extension table marks each extension "Public" or "PICO Only"; the ones we need most are "Public" (section 2-4). [?] whether "Public" extensions are really served through the Khronos loader on a consumer PICO 4 - first thing to test on the device.

**PICO SDK licence terms** ("PICO IMMERSIVE PTE. LTD - SDK LICENSE TERMS", `https://sf16-va.tiktokcdn.com/obj/eden-va2/6810eh7nuvojps/terms/pico-sdk-terms-global.html`), read but not accepted [D, summarised via a fetch tool - have someone read the original before relying on it]:
- Use "solely for the purpose of creating Authorized Applications"; "may not distribute any copy You make of the SDK"; no pre-installing/embedding SDK-built apps on third-party devices; no reverse engineering beyond what law permits; PICO may terminate access and "may choose in the future to charge"; acceptance includes consent to transmission of "certain computer information". No explicit commercial-use clause, nothing on sideloading.
- SDK files on GitHub (`PICO-Unity-OpenXR-SDK/LICENSE.md`, and the SDK bundled in XRoboToolkit) carry: "Dissemination of this information or reproduction of this material is strictly forbidden unless prior written permission is obtained from PICO Technology Co., Ltd." [V].

### Route 6: Unity (XRoboToolkit client), see section 6.

### Other routes noted, not pursued
- Legacy PICO native "Pxr_*" API (`libpxr_api.so` inside `pxr_api-release.aar` of the Unity SDK): exports 378 `Pxr_*` C functions including `Pxr_StartBodyTracking`, `Pxr_GetBodyTrackingData`, `Pxr_SetSeeThroughBackground` [V via `readelf`]. Technically callable from NDK without Unity, but undocumented for that use and under the proprietary notice. Fallback only.

---

## 2. Body tracking from native code

**Yes, there is an OpenXR extension, and it is in the public Khronos registry.**

- `XR_BD_body_tracking` (extension 386, vendor ByteDance, spec version 1, not ratified) is defined in the stock Khronos `openxr.h` 1.1.65 [V]: `xrCreateBodyTrackerBD`, `xrDestroyBodyTrackerBD`, `xrLocateBodyJointsBD`, `XrSystemBodyTrackingPropertiesBD.supportsBodyTracking`, joint sets `XR_BODY_JOINT_SET_BODY_WITHOUT_ARM_BD` (16 joints) and `XR_BODY_JOINT_SET_FULL_BODY_JOINTS_BD` (24 joints). So no PICO header is needed to compile against it.
- `XR_PICO_body_tracking2` ("PICO Only"): adds `xrStartBodyTrackingCalibrationAppPICO`, `xrGetBodyTrackingStatePICO`, plus per-joint velocity/acceleration and posture flags [D; function names also V as strings in `libopenxr_pico.so`]. Headers only in the gated PICO OpenXR SDK 3.0.0. Known issue per PICO: velocity/acceleration flags invalid in 3.0.0 [D].
- Also in the Khronos registry: `XR_BD_motion_tracker`, `XR_BD_body_tracking_auxiliary_metrics`, profile `/interaction_profiles/bytedance/motion_tracker_bd` [V]. PICO-only `XR_PICO_motion_tracking` gives raw tracker 6DoF; PICO says object-tracking mode and body-tracking mode are mutually exclusive [D].

**Joint order (24, SMPL-style)** [V, identical in Khronos `XrBodyJointBD` and PICO's `BodyTrackerRole`]:
0 Pelvis, 1 L hip, 2 R hip, 3 Spine1, 4 L knee, 5 R knee, 6 Spine2, 7 L ankle, 8 R ankle, 9 Spine3, 10 L foot, 11 R foot, 12 Neck, 13 L collar, 14 R collar, 15 Head, 16 L shoulder, 17 R shoulder, 18 L elbow, 19 R elbow, 20 L wrist, 21 R wrist, 22 L hand, 23 R hand. Each joint: pose (position + quaternion) and location flags; `allJointPosesTracked` per call. PICO states the solver is adapted from SMPL (CC BY 4.0) [D].

**Device/OS support**
- PICO native docs, both the body-tracking page and the SDK 3.0.0 extension table: `XR_BD_body_tracking` and `XR_PICO_body_tracking2` supported on "PICO Neo3 series, PICO 4 series, and PICO 4 Ultra series", system version 5.13.0 or later, with "PICO Motion Tracker (Official)" [D].
- PICO's tracker spec page lists compatibility with PICO 4 Ultra / 4 Pro / 4 / Neo3 [D, via search summary].
- Counter-signal: NVIDIA's Isaac Teleop docs say their PICO body tracking "currently targets the PICO 4 Ultra Enterprise" and call body tracking an enterprise feature in their WebXR/CloudXR path [D, search summary]. XRoboToolkit's README only talks about PICO 4 Ultra [V]. Neither proves consumer PICO 4 is excluded for a native app, but **consumer PICO 4 + 3 trackers through native OpenXR is [?] until tested.**
- 3 trackers (2 ankles + waist) as a full-body configuration: [D, press/NVIDIA summary]; upper body is inferred from headset + controllers. XRoboToolkit asks for a minimum of `MotionTrackerNum.TWO` in body-tracking mode [V].

**Calibration flow**
- Handled by the system "PICO Motion Tracker" app: users pair trackers and calibrate there; for the current trackers it is a "single-glance calibration" (look down at the ankle trackers) [D]. Apps can query connection/calibration state and can launch that app (`xrStartBodyTrackingCalibrationAppPICO` natively, `StartMotionTrackerCalibApp` in Unity) [D].
- With only `XR_BD_body_tracking` (Khronos loader) we cannot launch the calibration app or read detailed status from our app; the operator would open the PICO Motion Tracker app first. [?] whether launching it by Android intent works.

**Manifest**: the Unity SDK injects `<meta-data android:name="PICO.swift.feature" android:value="1"/>` when body tracking is enabled [V in `PXR_BuildProcessor.cs`]. [?] whether a native OpenXR app needs the same flag; plan to include it.

**Not Unity-only.** For reference, the Unity calls XRoboToolkit uses [V, `Assets/Scripts/TrackingData.cs`, `UI/UIOperate.cs`]: `PXR_MotionTracking.GetMotionTrackerMode`, `CheckMotionTrackerModeAndNumber(MotionTrackerMode.BodyTracking, MotionTrackerNum.TWO)`, `GetBodyTrackingSupported`, `StartBodyTracking(BodyTrackingMode.BTM_FULL_BODY_HIGH|LOW, boneLength)`, `GetBodyTrackingData(ref BodyTrackingGetDataInfo, ref BodyTrackingData)`, `StopBodyTracking`, `PXR_Input.GetMotionTrackerCalibState`, `GetMotionTrackerConnectStateWithSN`, `GetMotionTrackerLocations`. These P/Invoke into `Pxr_*` in `libpxr_api.so`.

**Rate**: `xrLocateBodyJointsBD` takes an arbitrary `XrTime`, normally called once per frame; PICO 4 display runs at 72 or 90 Hz, so ~90 Hz is the natural rate. [?] whether polling faster than the frame loop returns fresh data; 100 Hz is not established.

---

## 3. Passthrough / see-through

- `XR_FB_passthrough` is listed "Public" and supported on PICO Neo 3, PICO 4 and PICO 4 Ultra series in PICO's native extension table for SDK 3.0.0 [D]. It is a standard registry extension, so Khronos headers suffice [V]. PICO's own Unity OpenXR plugin uses exactly `XR_FB_passthrough` (`xrCreatePassthroughFB`, `xrCreatePassthroughLayerFB`, `xrPassthroughStartFB`) [V in source/binary strings].
- No enterprise-only restriction is documented for *displaying* passthrough. What is enterprise-gated is access to camera **images** (XRoboToolkit README: camera data "requires special approval through Pico's enterprise service" [V]); PICO states the system composites see-through itself and apps cannot read the frames [D]. We need display only, so this does not block us.
- Warning signs for consumer PICO 4:
  - Current PICO Unity doc for video see-through: "PICO 4 Ultra series (to use this functionality on PICO 4 series devices, you need to use SDK 3.1.0 or earlier versions)", OS 5.14.0+ [D]. So PICO has dropped PICO 4 from see-through in newer Unity SDKs; the bundled XRoboToolkit SDK is 3.1.2 [V], i.e. just past that cut-off.
  - `XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND` on PICO: a Godot forum thread reports a PICO 4 exposing only the opaque blend mode, and a clash between alpha-blend and FB passthrough on PICO [D, search summary]. Plan: enumerate blend modes at start, prefer `XR_FB_passthrough`, never enable both.
  - `enable_vst` meta-data is injected by the Unity SDK when see-through is enabled [V]; include it.
  - Consumer PICO 4 passthrough is a single colour camera, lower quality than the Ultra [general knowledge, D]; whether it is good enough for line-of-sight robot operation needs an operator's judgement on the device.
- Fallback if app passthrough fails: the system boundary see-through and the double-tap quick see-through still exist, but that hides the app; not a real substitute.

**Verdict: documented as supported on PICO 4 through native OpenXR, not enterprise-gated, but [?] on the actual device - second thing to test.**

---

## 4. Controller input

- Profile: `/interaction_profiles/bytedance/pico4_controller` (extension `XR_BD_controller_interaction`, promoted to OpenXR 1.1 core) [V in Khronos `xr.xml`]. Supported on PICO 4 series [D].
- Components [V]: left `x/click, x/touch, y/click, y/touch, menu/click`; right `a/click, a/touch, b/click, b/touch`; both `system/click` (system-reserved), `squeeze/click`, `squeeze/value`, `trigger/click`, `trigger/touch`, `trigger/value`, `thumbstick` (vec2, plus `/x`, `/y`), `thumbstick/click`, `thumbstick/touch`, `grip/pose`, `aim/pose`, `output/haptic`.
- Head pose: `xrLocateSpace` of a VIEW space in LOCAL/STAGE. Note `XR_EXT_local_floor` is listed only for PICO 4 Ultra [D]; use STAGE or apply a floor offset.
- Other bytedance profiles in the registry: `pico_neo3_controller`, `pico_g3_controller`, `pico_ultra_controller_bd`, `motion_tracker_bd` [V].

---

## 5. Build toolchain (no sudo)

### Installed and verified under `~/nova_teleop/android/` (1.6 GB total)
| Item | Path | Check |
|---|---|---|
| Temurin JDK 17.0.21.1+2 (GPLv2+CE, Adoptium tarball, SHA-256 matched) | `jdk/jdk-17.0.21.1+2` | `java -version` -> `openjdk version "17.0.21.1"` [V] |
| Android cmdline-tools 19.0 (build 13114758, classic sdkmanager) | `sdk/cmdline-tools/latest` | `sdkmanager --version` -> `19.0` [V]; `sdkmanager --list` works [V] |
| Gradle 8.13 (Apache-2.0, SHA-256 matched) | `gradle/gradle-8.13` | `gradle --version` -> 8.13 on the Temurin JVM [V] |
| Environment file (not added to any rc file) | `env.sh` | sets JAVA_HOME, ANDROID_HOME, ANDROID_USER_HOME, GRADLE_USER_HOME, PATH |
| Reference clones (read-only) | `refs/` | Khronos OpenXR-SDK + OpenXR-SDK-Source, PICO-Unity-OpenXR-SDK, XRoboToolkit-Unity-Client, unpacked PICO AARs (`refs/aar_extract`); `PICOMotionTrackerSample-Unity` clone failed (needs git-lfs), directory is nearly empty |
| Downloaded archives | `dl/` | 473 MB, can be deleted |

Usage: `. ~/nova_teleop/android/env.sh`. System JDK on the PC is 11 (too old for AGP 8); system `cmake` is 3.22.1, `ninja` and `adb` are absent.

Disk: ~44 GB free before, ~42 GB after (includes the ~340 MB unintended `~/.android` write and other agents' activity).

### Not installed - licence gate
All of these carry `android-sdk-license` (Android Software Development Kit License Agreement, `https://developer.android.com/studio/terms`) [V in Google's repository XML]. sdkmanager refuses to install them until the licence is accepted, so nothing can be compiled to an APK yet.

Package IDs for a build modelled on Khronos `hello_xr` (AGP 8.1.4, Gradle 8.5, compileSdk/targetSdk 34, minSdk 24, NDK 23.2.8568313, CMake >= 3.16) [V in `refs/OpenXR-SDK-Source/src/tests/hello_xr/build.gradle`]:
```
platform-tools
platforms;android-34
build-tools;34.0.0
ndk;23.2.8568313        (or ndk;25.2.9519653 / ndk;27.2.12479018 for a newer toolchain)
cmake;3.22.1
```
Approximate download ~1 GB, ~3 GB unpacked [estimate]. Command the owner would run (this is the acceptance step; I did not run it):
```
. ~/nova_teleop/android/env.sh
sdkmanager --licenses        # shows the agreement(s); typing y accepts
sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0" "ndk;23.2.8568313" "cmake;3.22.1"
```
`sdkmanager --licenses` may also offer `android-sdk-preview-license`; not needed, can be declined.

[?] exact compileSdk/NDK of PICO's own samples (they are inside the gated PICO OpenXR SDK zip). Docs give only AGP 8.4.0 and JDK 17+ [D]; Gradle 8.13 covers AGP 8.4 and newer.

Gradle wrapper: generate in the project with `gradle wrapper --gradle-version 8.13`; AGP and the Khronos loader AAR come from Google Maven / Maven Central (Apache-2.0, no gate) on first build, cached in `home/.gradle`.

---

## 6. Alternative: build the XRoboToolkit Unity client ourselves

Read from `refs/XRoboToolkit-Unity-Client` (commit `cdc5316`, 2026-08-10) [V]:
- Unity **2022.3.16f1** (`d2c21f0ef2f1`); README: "Use exact Unity version 2022.3.16f1", Android SDK 29, NDK 21.4.7075529. IL2CPP, ARM64, minSdk 30, targetSdk 31, package `com.xrobotoolkit.client`.
- Repo licence: **MIT** ("Copyright (c) 2025 XR Robotics") with an explicit note that the PICO Integration dependency has its own licence.
- Bundled **PICO Unity Integration SDK 3.1.2** as a local package (`com.unity.xr.picoxr`), licence = PICO proprietary notice quoted in section 1 [V]. Also bundles PICO enterprise AARs and three prebuilt AARs in `Assets/Plugins/Android` (`robotassistant_lib-i18n-release.aar`, `capturelib`, `fbolibrary`) with no source.
- A batch entry point exists: `ProjectBuild.BuildForAndroid` in `Assets/Editor/ProjectBuild.cs`; the accompanying `build_unity_android.py` is a Python 2 CI script tied to PICO's internal infrastructure, not usable as is.
- App ID is empty and entitlement check is off in `PXR_PlatformSetting.asset`; README FAQ still mentions a "No entitlement info" error fixed by putting the headset on the public internet, and a signing error linked to PICO's "number of APKs associated with a key exceeds limit" page [V].
- The app is far larger than we need (video streaming, audio, camera, enterprise calls).

What a headless Linux build needs:
- Unity Editor 2022.3.16f1 for Linux: tarball URL `https://download.unity3d.com/download_unity/d2c21f0ef2f1/LinuxEditorInstaller/Unity.tar.xz` answers HTTP 200, 3.08 GB [V, HEAD only - not downloaded]. Plus Android Build Support (IL2CPP + Unity's own NDK/SDK/OpenJDK), several more GB; likely 12-15 GB unpacked in total [estimate], over the 8 GB budget.
- **Unity licence activation**: batch mode will not build without an activated licence. This needs a Unity ID (account creation + login) and acceptance of the Unity Terms of Service (`https://unity.com/legal/terms-of-service`) and Editor terms. Personal licences are activated through Unity Hub login; serial-based command-line activation (`-serial -username -password`) is for paid seats [D]. [?] whether Personal can still be activated fully headless on 2022.3; reports of `com.unity.editor.headless` licence errors exist [D]. Unity Personal also has revenue/funding eligibility limits the owner must check for a company.
- Runtime libraries for the editor on a no-sudo machine: [?].

**Realistic? Not within the current constraints.** It is technically a known pattern (CI images do it), but it requires an account, two licence acceptances, ~15 GB, and probably one interactive activation. It also leaves us shipping PICO's proprietary SDK and three opaque AARs.

---

## 7. Signing, sideloading, manifest

- Developer mode (third-party guides, [D]): Settings > General > About > select "Software Version" 7 times, then Developer > USB Debugging; install with `adb install -r -g app.apk`; app appears under "Unknown" sources. `adb` comes from `platform-tools` (gated above). [?] whether current PICO OS requires a logged-in PICO account on the headset to expose developer options.
- Signing: any self-generated keystore (`keytool` from the JDK + `apksigner` from build-tools); debug builds are auto-signed by AGP. No PICO involvement for sideloading [D]. PICO limits how many package names one key may be associated with on their platform [D, XRoboToolkit FAQ link]; use one dedicated key.
- PICO developer account / app ID: needed for store submission and platform services (entitlement, accounts, IAP). Not documented as required to launch a sideloaded OpenXR app or to use body tracking / passthrough [D by absence]; XRoboToolkit ships with empty `appID` [V]. [?] on a consumer device.
- Manifest for a native OpenXR app on PICO:
  - Khronos loader boilerplate [V from `hello_xr`]: permissions `org.khronos.openxr.permission.OPENXR`, `OPENXR_SYSTEM`; `<queries>` for `org.khronos.openxr.runtime_broker` / `system_runtime_broker` providers and the `OpenXRRuntimeService` intent; `NativeActivity`; category `LAUNCHER`.
  - PICO meta-data [D, native "metadata setting" page]: `pvr.app.type=vr`, `pvr.sdk.version=OpenXR`, `pxr.sdk.version_code=5120` (minimum OS, e.g. 5.12.0 -> 5120; the page text also spells it `pvr.sdk.version_code` - the Unity SDK source uses `pxr.sdk.version_code` [V]). "If this metadata is not found ... runtime errors on versions 5.8.0 and lower".
  - Feature flags seen in the Unity SDK build processor [V], to copy: `PICO.swift.feature=1` (body tracking), `enable_vst=1` (video see-through), `enable_mr_safeguard`, `display_rate` (e.g. 90).
  - Ours: `android.permission.INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` for UDP.
  - PICO runtime permissions that exist [V]: `com.picovr.permission.HAND_TRACKING`, `EYE_TRACKING`, `FACE_TRACKING`, `SPATIAL_DATA`. No body-tracking permission string was found in the SDK [V by absence].

---

## 8. Recommendation

**Route 1 (native OpenXR), starting with only the Khronos SDK**, and adding the PICO OpenXR SDK 3.0.0 (PICO Loader) only if the device test shows we need `XR_PICO_body_tracking2` or the Khronos loader does not expose body tracking.

Reasons: every API we need (head, controllers, 24-joint body, passthrough) is in public Apache-2.0 Khronos headers; the build is plain Gradle + CMake and already 80% staged on the PC; the only gate is the Android SDK licence; the app is small (pose loop + UDP socket, trivial rendering) and fully ours with no proprietary binaries inside. Route 6 needs a Unity account and licence, a 15 GB editor, and redistribution of PICO's proprietary SDK.

Top risks, Route 1:
1. Consumer PICO 4 runtime may not report `supportsBodyTracking`, or may not expose `XR_BD_body_tracking` through the Khronos loader (docs say supported; no hardware evidence; NVIDIA and XRoboToolkit only mention the Ultra). Mitigation: PICO Loader from the gated SDK, then the `Pxr_*` API as last resort.
2. Passthrough on consumer PICO 4 from a native app may be unavailable or poor (PICO has removed PICO 4 from Unity see-through after SDK 3.1.0; blend-mode conflicts reported).
3. No in-app calibration/status without `XR_PICO_body_tracking2`; undocumented manifest flags (`PICO.swift.feature`, `enable_vst`) may be required; PICO OS on the unit may be below 5.13.0.

Top risks, Route 6:
1. Unity licensing and activation on a headless, no-sudo Linux box (account, ToS, possible GUI step, eligibility for Personal).
2. PICO SDK licence: proprietary, no redistribution; pinned to SDK 3.1.2 / Unity 2022.3.16f1, and newer SDKs drop PICO 4 see-through; opaque prebuilt AARs.
3. Same device-capability unknowns as Route 1 (body tracking and see-through on consumer PICO 4), plus a large codebase to strip down and maintain, and disk budget exceeded.

Both routes share the hardware unknowns; Route 1 lets us answer them in a day once the SDK licence is accepted.

### Milestones (Route 1)
0. Owner: accept Android SDK licence; install the five packages; confirm headset OS >= 5.13.0, developer mode on, trackers paired and calibrated in the PICO Motion Tracker app.
1. Build unmodified Khronos `hello_xr` (Vulkan or GLES) with PICO meta-data added; sideload; confirm it runs. Log `xrEnumerateInstanceExtensionProperties`, `xrEnumerateEnvironmentBlendModes`, `XrSystemBodyTrackingPropertiesBD`. **Go/no-go point for the whole route.**
2. Passthrough: `XR_FB_passthrough` full-screen layer under a transparent projection layer; operator judges usability.
3. Input: action set bound to `/interaction_profiles/bytedance/pico4_controller`; head, grip and aim poses; buttons, triggers, grips, sticks.
4. Body: `xrCreateBodyTrackerBD` (full body), `xrLocateBodyJointsBD` each frame with 3 trackers; check validity flags and rate.
5. UDP sender: fixed binary or JSON packet (timestamp, head, 2 controllers + inputs, 24 joints), target IP/port configurable; measure rate and jitter at 90 Hz on the robot side.
6. Minimal in-headset status panel (connection, tracker state, rate); display refresh set to 90 Hz via `XR_FB_display_refresh_rate`.
7. Release signing with a dedicated keystore, versioning, a one-command build script, operator instructions.
8. Only if needed: obtain PICO OpenXR SDK 3.0.0 (owner accepts PICO SDK License Terms) for the PICO Loader and `XR_PICO_body_tracking2` calibration/status calls.

---

## 9. Acceptances and logins the owner must do

Required for Route 1:
1. **Android Software Development Kit License Agreement** (`android-sdk-license`), `https://developer.android.com/studio/terms`. Accept with `sdkmanager --licenses` (after `. ~/nova_teleop/android/env.sh`), then run the install command in section 5.
2. Decide what to do about the Android CLI files in `~/.android` (section 0).

Only if Route 1 needs PICO's loader:
3. **PICO SDK License Terms** (Pico Immersive Pte. Ltd), accepted by clicking "Agree" in the download dialog at `https://developer.picoxr.com/resources/` (PICO OpenXR SDK 3.0.0). A PICO developer account login may be required [?].

Only for Route 6:
4. Unity ID account + login, **Unity Terms of Service** and Editor licence activation (Unity Hub or `Unity -batchmode -serial ... -username ... -password ...` for paid seats).
5. PICO SDK licence as in 3 (the SDK is already inside the repo, under the proprietary notice).

Not required for sideloading as far as documented: PICO developer account, app ID, store registration.

No licence step was involved in: Temurin JDK, Gradle, Khronos OpenXR repos, public GitHub clones, the Google cmdline-tools zip (direct URL; note the Google download web page itself shows terms before the link).

## Sources
- PICO native docs (read from page source): `https://developer.picoxr.com/document/native/` + `openxr-mobile-sdk-overview`, `openxr-sdk-quickstart`, `openxr-loader`, `about-extensions`, `body-tracking`, `motion-tracking`, `metadata-setting`, `release-notes`
- PICO Unity docs: `https://developer.picoxr.com/document/unity/body-tracking/`, `.../seethrough/`
- `https://developer.picoxr.com/resources/`
- Khronos: `https://github.com/KhronosGroup/OpenXR-SDK`, `https://github.com/KhronosGroup/OpenXR-SDK-Source`, `https://registry.khronos.org/OpenXR/specs/1.1/man/html/XR_BD_body_tracking.html`
- `https://github.com/Pico-Developer` (org listing), `https://github.com/Pico-Developer/PICO-Unity-OpenXR-SDK`
- `https://github.com/XR-Robotics/XRoboToolkit-Unity-Client`
- NVIDIA Isaac Teleop body tracking docs (`https://nvidia.github.io/IsaacCapture/main/device/body_tracking.html`), Godot forum thread on PICO 4 passthrough, AnExplorer PICO 4 developer-mode guide, picoxr.com tracker spec page (all via search summaries)
