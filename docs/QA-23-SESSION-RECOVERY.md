# QA-23 — Session recovery

`tests/QA23Recovery.kt` runs 1,000 seeded reconnect cycles through the real SDK endpoint (`Routes.endpoint`) and `ProjectionSession`, on all four routes (USB, USB debugging, wireless debugging, wireless). Each route opens a scripted `FakeTransport`; 16 cycles run at a time.

In each cycle the first attempt fails at one stage:

| Stage | Expected |
| --- | --- |
| Route cannot open: I/O error / timeout | Retry once (LOST / TIMEOUT) |
| Link drops before the greeting | Retry once (LOST) |
| Head unit never greets | Setup deadline, retry once (TIMEOUT) |
| Link drops after the greeting | Retry once (LOST) |
| Link drops while playing (after a key frame went out) | Retry once (LOST) |
| Head unit sends MD_EXIT while playing | End with DISCONNECTED, no retry |
| Head unit rejects the phone (HU_AUTHEN_RESULT) | End with REJECTED, no retry |
| Route denied (SecurityException) / invalid (IllegalArgumentException) | End with DENIED / INVALID, no retry |

Criteria for every cycle:

* A recoverable failure gives exactly one RETRYING event with the matching reason. The second attempt reaches PLAYING, and its output sends a key frame to the new transport.
* A terminal result ends the session at attempt 1 with that reason, and the route is opened only once.
* Every `Output` from an attempt that ended (and every output after close) is inactive and refuses video, audio and configuration. Nothing given to it reaches any transport.
* Every transport opened is closed. The last event is CLOSED (CANCELLED after a recovered cycle is closed by the app).

## Result (local)

1,000/1,000 cycles in 11.3 s, the same on three runs. 614 cycles recovered on the second attempt and 386 terminal cycles never retried. Each stage ran 90–117 times; each route 235–274 times. No defect was found.

## Limitations

The transports are scripted: the endpoint, session, retry policy and output handles are the real SDK code, but no real USB, socket or Wi-Fi link drops. Loopback reconnects are covered by QA-13 and QA-19 D. Backoff between attempts is the SDK's (250 ms for the first retry). No physical vehicle.
