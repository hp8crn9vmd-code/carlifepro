# CLP-IMP-06 — cancel a touch still down on pause and close

2026-12-18. This change continues the owner's authorization for engine improvements (CLP-IMP-01). It was found by QA-21.

## Change

The session counts the fingers the listener has seen go down and not come up (DOWN, POINTER_DOWN, POINTER_UP, UP, raw CANCEL; a gesture click is a whole tap). Sometimes a finger is still down when:

* the head unit sends VIDEO_ENCODER_PAUSE (it switched to its own screen), or
* the session closes (the head unit disconnected, or the phone closed it).

In those cases the listener first gets `onTouch` with a raw CANCEL (action 3, not a gesture) at the last position, including the second finger. Only then does it get `onVideoPause` / `onClosed`. With no finger down, nothing changes.

## Verification

* 165/165 JVM tests: 164 existing plus `aFingerStillDownIsCancelledOnPauseAndClose`.
* QA-21 C: before the change, both fingers stayed down in all three cases; after it, none did.
* New baseline `5636a71b146057c91f74a42ef69c852bf45d7f5f`. The engine JAR and full AAR were built twice with identical digests. The adapter AAR is the same as in CLP-IMP-05.
