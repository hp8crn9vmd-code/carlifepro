# CLP-IMP-07 — drop stale video on pause, start and reset; ask again for a lost key frame

2026-12-18. This change continues the owner's authorization for engine improvements (CLP-IMP-01). It was found by QA-22.

## Change

**Stale queued video.** When the head unit sends VIDEO_ENCODER_PAUSE, VIDEO_ENCODER_START (also GO_TO_FOREGROUND and VEHICLE_FOREGROUND, which start the video) or VIDEO_ENCODER_RESET, video still waiting in the transport queue was encoded for a picture the head unit no longer shows. Before this change it was sent anyway:

* up to 0.5 s of old P frames reached the decoder after the head unit resumed, ahead of the new key frame, which a decoder that restarted cannot decode;
* the frame stuck in the write kept its age, so the new key frame was refused as a backlog and the picture stayed frozen.

New `Transport.dropQueuedVideo()` removes every VIDEO message still waiting (not the one being written, which finishes) and restarts the age of the one being written. `StreamTransport` and `WifiTransport` implement it; the default does nothing, so other `Transport` implementations still compile. The session calls it on those four events, under the video lock. On RESET the session also waits for a key frame in the same step, so no P frame slips in between.

**Lost key frame request.** A key frame refused (queue full, or too large for the head unit) while a new request was throttled left no request outstanding. With an encoder that makes key frames only on request, the picture froze for good; with the SDK's 1 s key frame interval it froze for up to 1 s. The session now remembers that the answer was lost and asks again once the throttle interval (1.5 s) has passed. The throttle still limits requests to one per 1.5 s.

## Verification

* 168/168 JVM tests: 165 existing plus `queuedVideoIsDroppedButNotTheMessageBeingWritten`, `queuedVideoIsDroppedWhenTheHeadUnitPausesStartsOrResets` and `aKeyFrameRequestLostWithTheRefusedAnswerIsSentAgain`.
* QA-22 D and E failed on the previous engine and pass now:
  * D: 4 of 5 queued frames were written after PAUSE and 0 of 90 new frames got through in the 3 s after START. Now at most the frame being written goes out and the picture is back about 1 ms after START.
  * E: the picture never came back after the link recovered. Now a new key frame arrives 0.7–1.5 s after it.
* New baseline `8a5e5988a60d55fcd180d74f1e914093eb9293ae`. The engine JAR and full AAR were built twice with identical digests. The adapter AAR is the same as in CLP-IMP-05.
