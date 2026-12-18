# CLP-IMP-03 — bandwidth-adaptive link bitrate

2026-12-18. The owner asked for this feature after QA-17 recorded it as unavailable. It continues the owner's authorization for engine improvements (CLP-IMP-01).

## Behaviour

The session lowers the video bitrate when the link cannot carry the negotiated rate, and raises it again once the link is calm. It reports each change with `SessionListener.onLinkBitrate(bitrate)`. The negotiated bitrate (Baidu width tier capped by the head-unit ceiling) is always the upper bound.

1. **Down.** When the video queue overflows, the target becomes 0.8 of the measured drain. If the drain is not measured, or reads below 250 kbit/s (a meter window that caught a pause), the target becomes 0.7 of the current rate. There is at most one cut per second, a cut is at most a halving, and the target never goes below 500 kbit/s. A write stall (no progress for 1 s) is left to `WriteStallGuard` and does not cut.
2. **Settle.** If the queue still holds a frame for 150 ms or longer on three checks in a row (250 ms apart) at least 1 s after a cut, the target moves to 0.8 of the drain. This handles a cut that was limited to a halving.
3. **Up.** Every 3 s of calm (no congestion, no backlog, link busy less than 60 % of the time), the target rises ×1.25. It rises quickly up to 0.8 of the capacity measured at the last cut. Above that level, and above the rate of the last cut, it rises only 10 s after the last congestion. This avoids a sawtooth on a link that really is slow. Reaching the negotiated bitrate ends the limit.

`SessionConfig.adaptiveBitrate` (default `true`) turns it off. With it off, the behaviour is exactly that of CLP-IMP-02: refused frames and resume at key frames.

## SDK

`Output.targetBitrate` follows `onLinkBitrate` and is capped by the output format's bitrate. `ScreenCapture` applies it with `MediaCodec.setParameters(PARAMETER_KEY_VIDEO_BITRATE)` without restarting the encoder. An app that owns its encoder reads `output.targetBitrate` and does the same.

## Verification

* 163/163 JVM tests: 156 existing plus 5 for `LinkBitrate` (down, quick steps up to capacity, stalls and floor, unmeasured drain hold, settle) and 2 for the session (overflow lowers and calm raises; adaptive off).
* QA-17 part E: on a link at half the stream rate the first change came after 600 ms, and the last after 2.2 s. Every frame was accepted at 30 fps in the last 3 s of the slow link, with 0–3 ms latency. Without adaptation (part D), about 65 frames were refused. The negotiated bitrate returned 12.3 s after the link recovered.
* New baseline `b001fe9fbb5179f00ba64978423bffe7bfcc4eff`. The engine JAR, full AAR and adapter AAR were built twice with identical digests. The adapter AAR digest changed because the SDK sources changed.

## Historical SDK export

The `sdk-additions-34744ac` release holds the SDK sources and adapter AAR from before this change. QA-04 still checks its digests, checksums, patch and file modes. Its `sdk/src` files (and, since CLP-IMP-05, its `sdk/test` files) are now compared with baseline `5bd0483` (the last one carrying them), not the working tree. Its adapter is compared with the rebuilt adapter only while the repository still carries those sources. Every other exported file must still equal the repository.

## Limitations

The loopback rig shows that the drain meter can read far above the link rate while the kernel socket buffers fill, and near zero for a window that caught a pause. The halving bound and the 250 kbit/s plausibility floor keep the cuts sane. The settle rule only sees the engine's own queue, not the socket buffers. MediaCodec rate control and how fast it reacts to `PARAMETER_KEY_VIDEO_BITRATE` differ by device. QA-17 models the encoder with a ladder of libx264 encodes that switch at key frames.
