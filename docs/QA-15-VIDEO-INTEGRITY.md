# QA-15 — Video integrity

Predeclared criteria: real H.264 access units (libx264, FFmpeg lavfi `testsrc2`, CRF 14 so key frames exceed one 16 KiB write chunk) are passed one by one to `CarLifeSession.sendVideoFrame`, MediaCodec style (SPS/PPS as a separate codec-config buffer, frames without inline parameter sets). The phone side uses the production `StreamTransport` over a loopback TCP socket; the head-unit side parses outer frames with the production `FrameParser`/`InnerAssembler` and concatenates `VIDEO_DATA`. Every case must be byte-exact against an independently computed expected stream and decode frame by frame (FFmpeg `framemd5`, `-autoscale 0`, no decoder error output) to the same pictures as the decoded source.

| Case | Fixture | Requirement |
| --- | --- | --- |
| Baseline | 1280x720, 90 frames, baseline, GOP 30 | Config glued once in front of the first IDR; 90/90 frames identical |
| Long GOP | 1280x720, 300 frames, high profile, single IDR, 2 B-frames | 300/300 frames identical, decode order preserved |
| Small-packet head unit | Mazda 20622111 profile | Every `VIDEO_DATA` ≤ 15,000 B, frames split and reassembled byte-exact |
| Intentional drops | 1280x720, 90 frames, GOP 15 | Frames before START, before the first key frame, while paused and after resume until a key frame are refused exactly as predicted; the decoded output equals the source frames that were accepted |
| Resolution change by restart | 1280x720 → 1920x720 with PAUSE / new config / START | New parameter sets precede the new IDR; all frames identical across the change |
| Mid-stream reconfiguration | 1280x720 → 1920x720, config-only buffer then IDR, no PAUSE | Same as above. **Failed on the original engine** (new SPS/PPS never sent, 38 bytes missing, IDR decoded against stale SPS); fixed by CLP-IMP-01 |
| SPS level rewrite | Baseline level 5.2, `fixSps = true` | Only the SPS level byte changes (52 → 31); decoded pictures identical |

Run: `bash tests/qa15-video.sh` (needs FFmpeg with libx264). Local result on the CLP-IMP-01 candidate: 7/7 cases, 840 frames, about 7 s.

Limitations: software decoder and loopback TCP only. Head-unit hardware decoders, USB AOA timing, encryption-on video (covered separately by QA-09) and physical displays are not covered.
