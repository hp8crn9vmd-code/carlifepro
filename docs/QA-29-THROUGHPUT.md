# QA-29 — Throughput benchmark

`tests/QA29Throughput.kt` measures how much video and audio the engine can move, in two separate settings:

* **In-memory**: the engine's video and audio paths write into a counting transport. This is the cost of the engine itself (framing, H.264 scanning, queues), with no socket.
* **Loopback**: the same frames go through the production `StreamTransport` over one loopback TCP socket to a head unit that reads them with the production `FrameParser`.
* **Reference**: the same framed bytes written straight to a raw socket with no engine, under the same conditions, to show what loopback itself allows.

Video uses IDR frames of 4, 32 and 128 KB; audio uses 10 ms PCM packets. Each case runs for 3 s after a warm-up run, and two runs follow back to back. The runner prints MB/s, frames/s, process CPU (100 % = one core) and RSS.

Criteria (sanity bounds on one machine, not physical claims):

* Every frame and packet the engine accepted arrives at the head unit, in full.
* Loopback video with 32 and 128 KB frames reaches at least 50 % of the reference socket.
* In-memory video is at least 20× an 8 Mbit/s stream; audio at least 20× 192 kB/s (48 kHz stereo 16-bit).
* Each case of run 2 is within 2× of run 1.

## Result (local)

Runner: Linux amd64, 4 CPUs, OpenJDK 21.

| Case | Run 1 MB/s | Run 1 frames/s | Run 2 MB/s | Run 2 frames/s |
| --- | --- | --- | --- | --- |
| in-memory video 4 KB | 4,598 | 1,116,997 | 4,923 | 1,196,141 |
| in-memory video 32 KB | 6,871 | 209,556 | 7,129 | 217,439 |
| in-memory video 128 KB | 7,225 | 55,113 | 7,123 | 54,333 |
| in-memory audio 10 ms | 3,953 | 2,037,510 | 4,099 | 2,112,939 |
| loopback video 4 KB | 322 | 77,825 | 338 | 81,782 |
| reference socket 4 KB | 1,940 | 469,530 | 1,973 | 477,591 |
| loopback video 32 KB | 1,625 | 49,525 | 1,653 | 50,400 |
| reference socket 32 KB | 2,480 | 75,613 | 2,535 | 77,287 |
| loopback video 128 KB | 2,207 | 16,831 | 2,555 | 19,488 |
| reference socket 128 KB | 2,575 | 19,639 | 2,522 | 19,235 |
| loopback audio 10 ms | 190 | 97,868 | 196 | 101,256 |

Loopback with 32 KB frames reached 65 % of the reference socket in both runs, and 128 KB frames reached 86 % and 101 %. In-memory video moves about 7 GB/s with real frame sizes, which is about 7,000× an 8 Mbit/s stream. CPU was one core in-memory and about 2.5 to 2.8 cores on loopback (both ends in one process). RSS stayed between 273 and 285 MB with a 512 MB heap limit. All criteria were met and no defect was found.

Small 4 KB frames reach about 17 % of the reference: each frame is a separate write plus a queue hand-off between threads, which costs more than the bytes. A real stream at 30 to 60 frames/s needs less than 0.1 % of that rate, so this is not a limit in practice.

## Limitations

One machine, loopback TCP, no encryption, synthetic frames. No USB or Wi-Fi link, so these are not physical throughput numbers (QA-40). The six-socket wireless transport is not measured. CPU is the whole JVM process, which includes the head unit side on loopback.
