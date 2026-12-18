# QA-24 — Concurrency

`tests/QA24Concurrency.kt` runs 1,000 seeded races between the app closing a projection and everything else running at the same time. The races go through the real SDK endpoint, `ProjectionSession`, `CarLifeSession` and a loopback `StreamTransport` (the USB-debugging route), against a scripted head unit. Sixteen races run at a time. The close comes from one, two or three threads at once, at a seeded moment in one stage:

| Stage | What is running when the close comes |
| --- | --- |
| Startup | `start()` has just returned; the route may not have opened yet |
| Opening | The route is still connecting |
| Negotiating | The link is up; the head unit has not greeted |
| Authentication | The head unit has greeted; its authentication result is on the way |
| Media | Playing, with one thread pushing video and one pushing audio through the `Output` |
| Backoff | The first link was lost; the session is waiting to retry |

Criteria for every race:

* The session ends CANCELLED within 3 s, with exactly one CLOSED event and nothing after it.
* Every socket the route opened is closed, and every transport made from one is released exactly once.
* No uncaught exception on any thread, and no listener error.
* Media calls after the close return false instead of throwing, the media threads stop, and no output is still active.

## Result (local)

1,000/1,000 races in about 6.7 s, the same on three runs:

* Stages: 153–181 races each.
* Closing threads: 328 races with one, 342 with two, 330 with three.
* 954–958 links opened, each released exactly once.
* About 1.1–1.3 million media packets sent before the closes.
* 153 closes came after a retry.
* 0 uncaught exceptions.

No defect was found.

## Test correction after the first CI run

The first CI run failed 1 of 1,000 races (an OPENING race). The test counted a link as opened as soon as its socket connected. But when the close landed just after the connect, getting the socket's streams failed. The transport was never made, while the socket itself had already been closed by the attempt's cleanup. The test now counts only links that became a transport. It also requires every socket the route opened to be closed, so a socket released early is still checked. The library was not changed.

## Limitations

Only the loopback TCP stream route is raced. The other routes share the endpoint and session code, but their transports are not raced here. Seeded timing explores interleavings; it does not prove that none fails. No physical device.
