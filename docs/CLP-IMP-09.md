# CLP-IMP-09 — the screen encoder is asked for a profile with a matching level

2026-12-18. This change continues the owner's authorization for engine improvements (CLP-IMP-01). It was found by QA-35.

## Change

`ScreenCapture` configured the AVC encoder with the negotiated profile but no level. The OMX encoders of Android 10 and earlier refuse that combination: ACodec returns `INVALID_OPERATION` (-38) from `configureCodec`, `MediaCodec.configure` throws, and the session ends with `ERROR` before any frame is sent. On the API 29 emulator, `OMX.google.h264.encoder` refused it every time. Phones on Android 10 whose encoder still runs through OMX would fail the same way.

* The encoder is now asked for the negotiated profile with the lowest H.264 level (ITU-T H.264 table A-1) that fits the negotiated frame size, macroblock rate and bitrate. For example 1280×720 at 30 fps is level 3.1, and 1920×1080 at 30 fps is level 4.
* An encoder that still refuses the configuration (`IllegalArgumentException` or `MediaCodec.CodecException`) is reset and configured again with the same size, frame rate and bitrate and its own profile and level. For AVC that default is the baseline profile, which every head unit decodes.
* Nothing else changes. The public API is unchanged; `configureEncoder` and `avcLevel` are internal.

## Verification

* New SDK tests: `avcLevelFitsTheNegotiatedFormat` (levels 3 to 5.2) and `encoderThatRefusesTheProfileFallsBackToItsDefaults` (an encoder that refuses any profile is reset and configured without profile and level, keeping bitrate and frame rate). `negotiatedFormatReachesCodec` now also checks the profile and level. 20 SDK tests in all.
* QA-35 on the API 29 emulator: before this change the capture session ended with `ERROR` and 0 frames (`[OMX.google.h264.encoder] configureCodec returning error -38` in logcat). With this change QA-35 passed on API 29 and 35 in [CI run 50324595161](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50324595161), with the full regression.
* New baseline `0cb12058b11ee283d24d4af422a42b97ed183a27`. The engine JAR is unchanged. The full AAR (`29c64e18…b78d`) and adapter AAR (`2420731d…f338`) were built twice from clean trees with identical digests.
