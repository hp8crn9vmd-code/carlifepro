# QA-28 — Latency benchmark

`tests/QA28Latency.kt` measures latency on the public SDK route (`Routes.debug`: one TCP stream on loopback). The head unit reads with the production `FrameParser`. All times are `System.nanoTime` on one machine, so no clocks need to agree.

| Metric | From → to |
| --- | --- |
| connect | `start()` → the head unit accepts the link |
| handshake | accept → CONNECTED (the phone accepted HU_PROTOCOL_VERSION) |
| to playing | CONNECTED → the `Output` handed to the app (INIT and START follow the greeting at once) |
| first frame | `Output` handed out → its first key frame read by the head unit |
| frame | a 6 KB frame given to the `Output` → read by the head unit (30 fps) |
| touch | the head unit writes TOUCH_ACTION → the app's `onTouch` |
| reconnect | the head unit drops the link → the next `Output` (includes the SDK's 250 ms first-retry backoff) |

After a warm-up of 20 sessions, two runs of 100 sessions each go back to back; 40 sessions in each run include a reconnect. The runner, transport, sample sizes and P50/P95/P99 are printed.

Criteria (sanity bounds on loopback, not physical claims):

* P99 of handshake and first frame ≤ 250 ms.
* P99 of frame and touch ≤ 100 ms.
* P99 of reconnect ≤ 1,000 ms.
* Each P50 of run 2 within 3× of run 1, or within 1 ms of it.

## Result (local)

Runner: Linux amd64, 4 CPUs, OpenJDK 21. Times in milliseconds.

| Metric | n per run | Run 1 P50 / P95 / P99 | Run 2 P50 / P95 / P99 |
| --- | --- | --- | --- |
| connect | 100 | 0.72 / 1.34 / 3.23 | 0.66 / 1.00 / 1.31 |
| handshake | 100 | 0.73 / 1.22 / 4.46 | 0.63 / 0.91 / 5.15 |
| to playing | 100 | 0.16 / 0.34 / 0.59 | 0.12 / 0.17 / 0.67 |
| first frame | 100 | 0.17 / 3.29 / 4.37 | 0.12 / 1.97 / 3.71 |
| frame | 2,000 | 0.29 / 0.43 / 0.70 | 0.27 / 0.41 / 0.97 |
| touch | 700 | 0.14 / 0.26 / 0.50 | 0.13 / 0.24 / 0.49 |
| reconnect | 40 | 252.8 / 254.5 / 255.0 | 252.4 / 254.7 / 254.7 |

All bounds were met and the two runs agree. Reconnect is the 250 ms backoff plus about 2.5 ms of work. No defect was found.

The first local run also showed a mistake in the test itself: frame numbers restarted in run 2 while the head unit's arrival map was shared, which gave negative times. Frame numbers are now unique across runs.

## Limitations

These are loopback numbers on one machine. They include no USB or Wi-Fi link, and no head unit decode or display time. They must not be read as physical latency (QA-41).
