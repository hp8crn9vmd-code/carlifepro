# CLP-IMP-02 — bounded video backlog under a slow head unit

2026-12-17. This change continues the owner's authorization for engine improvements (CLP-IMP-01). It was found by QA-16.

## Changes

1. `DrainMeter` takes a lower sample at once and smooths only rises. A head unit that slows down shrinks the queue limit in the next window instead of after several.
2. `StreamTransport.drainBytesPerSec` is the lowest of three rates: the windowed meter, the progress of the video write in progress (once it has taken 50 ms), and the rate of the last video write that took 50 ms or more. Writes on a fast link take well under 50 ms, so nothing changes there. Whole-write mode (Mobis CCNC) is excluded because a single write reports no progress.
3. `Transport.oldestVideoAgeMs` is new and implemented by the stream and Wi-Fi transports. The session counts a queued frame older than 500 ms (`VideoQueueLimit.MAX_BACKLOG_MS`) as an overflow, in addition to the existing frame and byte limits.

## Verification

* 156/156 JVM tests: 153 existing plus 3 new tests for the drain meter, the age rule and the in-progress rate.
* QA-15 7/7 unchanged; QA-16 7/7 in three consecutive runs. Max latency with the slow reader dropped from 2.5 s to 1.06 s.
* New baseline `5bd0483`. The new engine JAR and full AAR were built twice with identical digests. The adapter AAR digest is unchanged.
