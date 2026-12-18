# QA-30 — Short stress

`tests/QA30Stress.kt` runs three lanes side by side for 5 minutes (`QA30_SECONDS`, default 300) on the public SDK route (`Routes.debug`, loopback TCP). Each lane is an app that streams 30 fps video (key frames on request and every 3 s) and 10 ms PCM audio to the current `Output`, and a head unit that reads with the production `FrameParser` and sends touches every 100 ms. Sessions last 20 to 60 s; then the app closes the session and starts a new one.

Every 1 to 3 s each lane injects one seeded fault (`QA30_SEED`, default 30):

| Fault | What happens |
| --- | --- |
| drop | the head unit closes the link; the SDK must reconnect |
| garbage | 16 to 416 random bytes from the head unit between valid messages |
| pause | VIDEO_ENCODER_PAUSE, then VIDEO_ENCODER_START 0.2 to 1 s later |
| stall | the head unit stops reading for 0.3 to 1.5 s |
| restart | the app closes the session and starts a new one |
| unknown | a burst of unknown and malformed messages |

Criteria:

* After every fault, media flows again: at least 10 new video frames reach the head unit within 5 s (7 s after a stall).
* No session ends by itself; every close finishes within 5 s with `CANCELLED`.
* No uncaught exception and no listener error.
* Heap after GC, sampled every 15 s: the median of the last third within 16 MB of the first third.
* Threads and file descriptors back to the baseline (taken after a 3 s warm-up) once every lane has stopped.

## Result (local)

Runner: Linux amd64, 4 CPUs, OpenJDK 21.

**First run, previous SDK: FAIL.** After 46 s, lane 3's session ended with `CLOSED attempt 3 LOST` after its third link drop. Each earlier drop had recovered, but the SDK's retry limit counted failures over the whole session, not per outage. Fixed by [CLP-IMP-08](CLP-IMP-08.md).

**With CLP-IMP-08: PASS.**

| Lane | Sessions | Links | Faults | Video frames | Audio | Touches | Recovery P50 / max |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | 28 | 56 | 108 (28 drops) | 9,299 | 53 MB | 7,206 | 304 / 1,405 ms |
| 2 | 27 | 53 | 113 (26 drops) | 9,274 | 53 MB | 7,212 | 298 / 1,441 ms |
| 3 | 24 | 55 | 113 (31 drops) | 9,333 | 54 MB | 6,966 | 304 / 1,479 ms |

All 334 faults recovered. Heap after GC stayed between 6.2 and 7.2 MB (first third median 6.9 MB, last third 6.7 MB). Threads 6 → 6 and fds 12 → 12 after stop. No uncaught exception and no listener error.

Recovery after a drop is the SDK's 250 ms first backoff plus about 50 ms. The slowest recoveries (about 1.4 s) follow a stall, measured from the moment the head unit reads again.

## CI result

[CI run 50296562660](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50296562660), PASS with the same seed. 332 faults (80 drops) all recovered; recovery P50 297 to 299 ms, max 1.48 s (after a stall). Heap after GC 13.2 MB first third, 12.9 MB last third. Threads 6 → 6, fds 14 → 14.

## Limitations

Loopback on one machine, synthetic media, no encryption. This is a short stress; 2 h and 8 h endurance runs are deferred to the post-stable milestone, as the roadmap says.
