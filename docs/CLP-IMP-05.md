# CLP-IMP-05 — exact touch mapping into the app's content

2026-12-18. This change continues the owner's authorization for engine and SDK improvements (CLP-IMP-01). It was found by QA-20.

## Change

`Touch.fit` (SDK) maps a head-unit touch, in encoded video pixels, into the app's content (aspect fit, centered), and rejects the gesture when a pointer lies in a bar. It used doubles: `(x - left) / scale`, truncated. A point that lands exactly on a content pixel boundary could come out one pixel short. Now the content coordinate is an exact fraction of 64-bit integers, compared with the bounds and floored.

## Verification

* QA-20: 10,240 fits equal an independent exact oracle. Before the change, 6 of 2,019 accepted points were one pixel off.
* `SessionTest.fitRejectsBarsAndPreservesPointerIds` gained the 768x432 → 1600x720 boundary case (the SDK test count is unchanged).
* New baseline `2d6639e1a7e543b538c2321958cd3f6dace60dfc`. Engine JAR unchanged. The full AAR and adapter AAR were built twice with identical digests, which differ from before because the SDK classes changed.
