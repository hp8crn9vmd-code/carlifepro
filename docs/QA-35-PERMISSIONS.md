# QA-35 — Permissions

## On the emulator (CI `emulator` job, API 29 and 35)

After QA-34, `tests/qa34/QA34Emulator.kt` runs the screen-capture path of the QA-32 consumer app. The app's `ProjectionService` is the foreground service the integration guide asks for. The host taps the system consent dialog through `uiautomator`. The head unit for capture listens on port 7301.

| Case | What the test does | Check |
| --- | --- | --- |
| Consent denied | The app asks for MediaProjection consent; the test taps Cancel | The app logs the denial; no link opens within 5 s; no frame is captured |
| Consent granted | The test taps Start / Start now | The app goes to the foreground with type `mediaProjection` (confirmed in `dumpsys`) and starts `ScreenCapture`. At least 30 encoded frames, from the emulator's real AVC encoder (SPS and IDR NAL units seen), reach the head unit |
| App stopped | `am force-stop` during capture | The capture link closes; nothing reconnects |

From API 34 the app asks with `MediaProjectionConfig.createConfigForDefaultDisplay()`, so the dialog offers the whole display.

## Covered elsewhere

* **USB permission:** granted, denied and attach/detach are covered by `AndroidTest.usbSelectionAttachPermissionAndDetach` (Robolectric, every CI run). Denial ends a session with `DENIED` and no retry (QA-08 SDK denial, QA-10). Losing the permission after a lost link ends it with `DENIED` at once (QA-25 I).
* **Consent revoked by the system** (`MediaProjection.Callback.onStop`): `AndroidTest.consentRevocationClosesPendingSession` and `captureReusesDisplayAndReleasesItWhenRevoked` check that the session closes and the virtual display is released.
* **No global touch injection:** the library sources contain no `injectInputEvent`, `Instrumentation`, accessibility service or `INJECT_EVENTS`, and the AAR manifest asks for no permission at all. Head-unit touches only reach the app's `Listener.onTouch`, which the app maps with `Touch.fit` and applies to its own content (QA-36 API audit, QA-20).
* **Playback audio capture:** `ScreenCapture(playback = true)` needs `RECORD_AUDIO`, which the host app declares and asks for. The SDK never asks for it.

## Result

**First run (run [50321391115](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50321391115)): FAIL on both API levels.** Consent denied passed on both. With consent granted:

* API 35 sent 1 key frame (SPS, PPS and IDR) and then nothing, because the screen did not change and a virtual display renders only on a change. The test app now redraws a counter every 33 ms while it captures. This was a test defect.
* API 29 sent no frame: the capture session ended with `ERROR`. The next run's media log showed `[OMX.google.h264.encoder] configureCodec returning error -38`: the OMX encoder of Android 10 refuses a profile set without a level. This was a library defect, fixed by [CLP-IMP-09](CLP-IMP-09.md).

**With CLP-IMP-09: PASS** in [CI run 50324595161](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50324595161). API 29 (dialog buttons CANCEL and START NOW): denied, no link and no frame; granted, 31 encoded frames with NAL types 1, 5, 7 and 8 and the service in the foreground; force stop closed the link with no reconnect. API 35 (buttons Cancel and Start): the same, with 30 frames.

## Limitations

The emulator cannot revoke consent through its own UI in a scripted way, so revocation is tested with Robolectric shadows. USB permission on real hardware is QA-39.
