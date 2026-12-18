# QA-20 — Touch accuracy

Two parts, in `tests/QA20Touch.kt`.

| Part | What runs | Criterion |
| --- | --- | --- |
| A. Engine | 1,280 seeded touches from the head unit on the TOUCH channel, over 8 encoded sizes (768x432 to 1920x1080, portrait 720x1280 and 1072x1920, square 1024x1024, as QA-14 negotiates them). Both modes: TOUCH_ACTION (down, up, move, cancel, pointer down/up with index) and the 10 gesture messages. About 60 % carry a second finger | Every touch reaches `SessionListener.onTouch` in order, with the exact action, pointer index, coordinates and gesture flag |
| B. SDK geometry | Each touch is built into `Touch` as the SDK route does (video size, pointer ids 0 and 1) and fitted with `Touch.fit` into 8 content sizes (phones landscape and portrait, tablet, square, odd 801x479): 16,368 coordinates in 10,240 fits, biased to the edges and up to 40 px outside the video | An independent oracle in exact integer arithmetic (aspect fit, centered) decides each point. A pointer in a bar or outside the video rejects the whole gesture. Otherwise every point maps to the oracle's content pixel, and pointer ids are kept |

## Result (local)

Passed after the fix: 1,280/1,280 touches exact, and 10,240 fits (2,019 accepted, 8,221 rejected) all equal the oracle.

## Defect found and fixed (CLP-IMP-05)

The previous `Touch.fit` computed in doubles and truncated. **6 of 2,019** accepted points came out one pixel short. For example, 768x432 video into 1600x720 content: scale 0.48, top bar 43.2 px, and y 372 maps to exactly 685, but the old code gave 684. No point was wrongly rejected or wrongly accepted in this run. The same rounding can, however, put an exact boundary on the wrong side of zero. [CLP-IMP-05](CLP-IMP-05.md) maps with exact integer arithmetic.

## Limitations

The SDK route's construction of `Touch` (an Android-only class) is mirrored in the test, not run. A second finger at exactly (0, 0) cannot be told apart from no second finger on the CarLife wire; this is a protocol property. No physical touchscreen was used.
