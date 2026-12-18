# QA-25 — Fault injection

`tests/QA25Faults.kt` injects ten classes of fault. A seeded proxy sits between the phone's `StreamTransport` and a head unit on loopback. The socket buffers are small (16 KiB), as on a USB link, and the head unit reads with the production `FrameParser`. Route-level faults go through the real SDK endpoint and `ProjectionSession`.

Each fault must end in one of two ways:

* **Bounded recovery:** the session stays up, and the data after the fault arrives exactly.
* **A clean terminal state:** the session ends within its bound with the right reason, and everything is closed.

No fault may cause an uncaught exception.

| Part | Fault | Required outcome | Result (local) |
| --- | --- | --- | --- |
| A | 0–40 ms delay on every chunk, both ways | Recovery | Connected; 200/200 frames and 50/50 touches exact |
| B | Every chunk cut into 1–7 byte writes, both ways | Recovery | 200/200 frames, 50/50 touches exact |
| C | 40 bursts of random bytes from the head unit | Recovery | Framing lost 40 times and recovered 40 times; session stayed up; touches and 50/50 frames exact after |
| D | 2,000 nonsense, over-declared and too-short messages on CMD and TOUCH | Recovery | Session stayed up; then 50/50 touches and 50/50 frames exact |
| E | The head unit's stream ends in the middle of a message (30 seeded offsets) | Terminal | Closed by the head unit within 3 s each time; outputs refused after |
| F | The head unit stops reading for 2.5 s | Recovery | The encoder was told to suspend after 1 s; 67 frames refused; queue bounded at 78 KiB; after reading resumed, the encoder was told to resume with a key frame and 30/30 new frames arrived |
| G | A listener that throws from every callback | Recovery | 35 exceptions absorbed; touches, keys and 50/50 frames exact |
| H | The route cannot open ("Too many open files") | Terminal | 4 attempts with 250/500/1000 ms backoff, then LOST after about 1.8 s |
| I | Permission revoked after a lost link | Terminal | One retry, then DENIED at attempt 2 with no more retries |
| J | Codec failure reported by the capture side while playing | Terminal | ERROR with no retry; transport closed; output refused |

10/10 passed in about 10 s, the same on three runs, with 0 uncaught exceptions. No defect was found.

## Limitations

* Loopback TCP stream with a byte-level proxy. The six-socket wireless transport is not proxied.
* The codec failure is the capture side's report (`captureFailed`), not a real MediaCodec error.
* Resource exhaustion is simulated by the route.
* No physical device.
