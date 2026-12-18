# QA-26 — Memory leak

`tests/QA26Memory.kt` measures the JVM heap after a full GC (the lowest of five GC passes) at quiescent points. The test drives the public SDK route (`Routes.debug` over loopback) against a head unit that greets, starts the video, and sends touches and keys while it reads. The budgets are declared in the test before it runs:

| Part | Load | Budget |
| --- | --- | --- |
| A. Repeated projections | 400 cycles. Each cycle connects, plays, sends 300 video frames and 300 audio packets, receives touches and keys, and closes. After 40 warm-up cycles, the heap is measured every 40 cycles (10 points). | Least-squares growth ≤ 1 KiB per cycle; last point ≤ first + 4 MiB |
| B. One long session | 36,000 frames (20 minutes at 30 fps) and 36,000 audio packets; measured every 3,600 frames | Growth ≤ 2 KiB per 1,000 frames; last point ≤ first + 4 MiB |
| C. Threads | Live JVM threads at every quiescent point of A | At most the warm-up level + 2 |

The series (part, cycles or frames, heap bytes, RSS kB, threads) is written to `qa26-memory.csv` and printed in the log.

## Result (local, two runs)

| | Run 1 | Run 2 |
| --- | --- | --- |
| A heap, first → last | 2,069 → 2,088 KiB | 2,094 → 2,112 KiB |
| A growth per cycle | 33 B | 32 B |
| B heap, first → last | 2,457 → 2,458 KiB | 2,481 → 2,482 KiB |
| B growth per 1,000 frames | 30 B | 35 B |
| C threads at each quiescent point | 7 (warm-up 7) | 7 (warm-up 7) |

The measured growth is under 4 % of the budget. Part A gains about 18 KiB once, between the first and second points (JIT and class data), then stays flat. Each run takes about 40 s. No defect was found.

## Result (CI)

[Run 50283001189](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50283001189): heap after warm-up 10,375 KiB, then 10,395 KiB after 400 cycles (+32 B per cycle). The long session stayed at 10,765–10,766 KiB (+26 B per 1,000 frames). Threads were 7 at every point.

## Limitations

* Desktop JVM heap only. The Android ART heap and native MediaCodec and display buffers are not measured (QA-34).
* Loopback stream route and synthetic media.
* RSS is recorded but not judged, because JIT and GC make it noisy.
