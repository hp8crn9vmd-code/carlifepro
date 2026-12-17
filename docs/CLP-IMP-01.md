# CLP-IMP-01 — authorized engine improvements and new baseline

2026-12-17. The project owner authorized direct changes to the engine for performance and reliability (decision recorded in the project thread). This supersedes the "originals are never modified" rule for the changes below only; the guard now pins the new baseline instead.

## Changes

1. **Defect fix — codec reconfiguration mid-stream** (`CarLifeSession.setCodecConfig`). A codec-config buffer that differs from the previous one now marks the parameter sets as pending, so they are sent in front of the next key frame and stale P frames in between are held back. Before, the new SPS/PPS were stored but never transmitted unless the head unit paused and restarted video, so an encoder reconfiguration (size or profile change) produced a corrupt picture. Found by QA-15; regression test `newCodecConfigMidStreamIsSentBeforeTheNextKeyFrame`.
2. **Performance — allocation-free H.264 scanning** (`AnnexB`). One inline scanner replaces the per-call list of start-code arrays and skips three bytes at a time where no start code can begin. `isKeyFrame` stops at the first slice (all slices of a picture share the NAL type), and the new `isConfigOnly` stops at the first non-SPS/PPS unit. Measured on 90 real 720p frames (JDK 21, same machine): `isKeyFrame` + `nalTypes` + `fixSps` per frame 77 µs → 16 µs (≈4.8×), with no per-frame garbage beyond `nalTypes`' result list. A seeded 20,000-case test compares the scanner with the previous reference algorithm.
3. **Performance — zero-copy stream writes** (`StreamTransport`). The writer sends the outer header and then 16 KiB slices straight from the message array instead of copying every message into per-chunk arrays first. Write boundaries are unchanged (QA-10 split-write cases still apply).

## Verification

* JVM suite: 153/153 (150 existing + 3 new), the two credential-dependent tests remain excluded. `tests/LegacySuite.kt` now requires exactly 153.
* QA-15: 7/7 video integrity cases.
* New baseline commit pinned in `tools/targets.sh`; new engine JAR and full AAR digests pinned in `tools/artifacts.sha256` after independent rebuilds. The adapter AAR digest is unchanged because the SDK sources did not change.
* CLP-QA06-01 is now part of the baseline itself; the guard no longer reconstructs it separately.
