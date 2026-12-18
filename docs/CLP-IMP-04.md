# CLP-IMP-04 — audio buffers queued whole or not at all

2026-12-18. This change continues the owner's authorization for engine improvements (CLP-IMP-01). It was found by QA-18.

## Change

`CarLifeSession.audioData` splits a buffer larger than the packet limit (100 KiB for MEDIA, 50 KiB for TTS and VR, less for small-packet head units and with encryption). Before this change, it checked the audio queue (at most 180 queued messages) before each piece. A buffer that met a nearly full queue was therefore sent in part, and `false` was returned. Now:

1. One check covers all pieces: the buffer is refused when the queue cannot take all of them. The queue only shrinks while it is checked, so the check holds.
2. The check and the queueing run under one audio lock, so concurrent audio calls cannot interleave pieces.
3. INIT, STOP, PAUSE and RESUME are still never held back by a full queue. The content-key and handshake rules are unchanged.

`false` now always means that nothing of the buffer was sent.

## Verification

* 164/164 JVM tests: 163 existing plus `aSplitAudioBufferIsQueuedWholeOrNotAtAll`.
* QA-18 16/16. Part D failed before the change (204,800 B of refused buffers reached the head unit) and passes after it. QA-15, QA-16 and QA-17 are unchanged.
* New baseline `366479678c230ec7fcd9d4595babc347508c20c5`. The engine JAR and full AAR were built twice with identical digests. The adapter AAR is unchanged.
