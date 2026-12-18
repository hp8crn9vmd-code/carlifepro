# QA-34 — Android emulator

The `emulator` CI job boots an Android emulator for each API level in its matrix (29, the SDK's minimum, and 35, the target). Each run uses the x86_64 image with KVM, through `reactivecircus/android-emulator-runner`. The job then runs `tests/qa34-emulator.sh`, which:

1. builds the SDK from this tree and checks its pinned digests;
2. builds the QA-32 consumer app (full SDK, debug) and installs it;
3. runs a head unit on the host (`tests/qa34/QA34Emulator.kt`, the engine's own `FrameParser`), which the app reaches over `adb reverse tcp:7300`.

The app starts in test mode (`--ei debugPort 7300`): it opens a `ProjectionSession` on the USB debugging route and feeds each `Output` synthetic 30 fps video and 10 ms PCM. The head unit then drives these steps and checks the projection after each one:

| Step | Check |
| --- | --- |
| Launch | The app connects; 30 frames arrive within 20 s |
| Touches | 5 taps (10 events) from the head unit reach the app's `onTouch` (logcat) |
| Link loss | The head unit closes the link; the SDK reconnects and frames flow again |
| Background | HOME: the activity stops, the session keeps sending |
| Foreground | Back to the activity; frames keep flowing |
| Rotation | The activity is recreated: the old session closes its link, the new one connects and plays; then rotate back |
| Force stop | `am force-stop`: the link closes |
| Log | No `FATAL EXCEPTION`, no AndroidRuntime error and no ANR for the app; at least 4 PLAYING events |

This exercises the SDK on ART: dex, Android sockets and threads, the activity lifecycle and process death. QA-32 already covers the build, and the desktop-JVM QA tests cover the protocol in depth.

## Not covered here

* **MediaProjection consent:** run in the same job right after these steps, as [QA-35](QA-35-PERMISSIONS.md).
* **USB accessory** needs a head unit on USB, which the emulator does not have (virtual hardware unavailable: blocked here, QA-39 on a phone).
* **Native wireless:** the same, for Wi-Fi Direct and a hotspot.

## Result

**PASS** in [CI run 50324595161](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50324595161) on API 29 (default image) and API 35 (google_apis), x86_64. On both: launch 30 frames; 10 of 10 touch lines reached `onTouch`; reconnect after link loss, background, foreground, rotation and rotation back each 30 frames; force stop closed the link; logcat had 4 PLAYING and 2 CLOSED events and 0 crash or ANR lines. There was no local run, because this environment has no KVM.
