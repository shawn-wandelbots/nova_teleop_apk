# Nova_teleop (PICO 4 headset app)

Headset app for teleoperating an AgiBot A3 Ultra humanoid from a PICO 4 with two controllers
and three PICO motion trackers (two ankles, one waist). The operator works by line of sight,
so the app streams tracking data only; it does not show robot video.

**Status: no app code yet.** This repository currently holds the research the app will be
built on. The robot-side code lives in the companion repository `nova_teleop_bridge`.

## Planned approach

A native OpenXR app (C/C++ with the Android NDK and Gradle), built from the command line
without the Unity editor. It reads:

- head pose and both controller poses, with triggers, grips, sticks and face buttons;
- 24 body joints from PICO body tracking (`XR_BD_body_tracking`), driven by the motion trackers;

and sends them over UDP on the local network. The wire format is the one defined in
`nova_teleop_bridge/docs/WIRE_FORMAT.md`.

## Open questions, to be settled on the headset

1. Does a consumer PICO 4 expose body tracking to a native OpenXR app?
2. Is video passthrough available to a native app on a consumer PICO 4?
3. Does tracking keep running when the headset is not worn on the face?

The first milestone is a minimal sample app that logs the available OpenXR extensions and
environment blend modes: a go/no-go test for questions 1 and 2.

## Contents

- `docs/APK_FEASIBILITY.md`: build routes compared, toolchain, licences that must be accepted.
- `docs/XROBOTOOLKIT_CONVENTIONS.md`: coordinate frames and data layout of the open-source
  XRoboToolkit app, used as the reference implementation.

## Licences to accept before building

- Android SDK License Agreement (required for the SDK platform, build-tools and NDK).
- PICO SDK License Terms, only if PICO's own OpenXR loader turns out to be needed.
