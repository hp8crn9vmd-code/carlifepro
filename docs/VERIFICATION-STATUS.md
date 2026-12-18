# CarLifePro — Verification status

2026-12-13 | [Roadmap](VERIFICATION-ROADMAP.md) | [Evidence / defects](VERIFICATION-LOG.md)

## Checkpoint

- Current reviewed source: `dd7c6a718fe206ea28fa9670f09842dbed654a48`; pinned original: `a5230a6eee98155a4bae172ee77af47254a149d6` (81 reference files; 80 unchanged, one exact authorized correction CLP-QA06-01).
- Existing evidence: Corrected candidate full regression passed: 150 JVM, 16 SDK, 44 Python. Two credential-dependent tests explicitly excluded. Three independent builds match newly pinned engine/full AAR digests; historical adapter AAR unchanged.
- [Pre-merge run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49122014373) | [Main run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49123558250)
- CarLife: use Python receiver and fault proxy; test BAIDU/AS_REQUESTED/fixed; PCM only on wire; credential authorization remains unresolved. No full-engine publication.
- New roadmap acceptance: **29/38 software, 0/4 physical; 29/42 total**. QA-08 remains blocked; QA-14 display negotiation verified at simulated scope with limitations. P04 complete. Next independent gate: P05 / QA-31.

- 2026-12-17 — [CLP-IMP-01](CLP-IMP-01.md): owner-authorized engine improvements (mid-stream codec reconfiguration fix, allocation-free H.264 scanning, zero-copy stream writes). New pinned baseline `f2c82022477117def2add1a951dc475a4af4bcc7`; new engine JAR and full AAR digests reproduced twice locally (the previous digests reproduced on the same toolchain); adapter AAR unchanged. 153 JVM tests. [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50140785582): guards, QA-06 100,000/100,000, 153 JVM, 16 SDK, 44 Python, QA-15 7/7, QA-04 and pinned digests all passed.

- 2026-12-17: [CLP-IMP-02](CLP-IMP-02.md) bounds the video backlog under a slow head unit. QA-16 found it (2.5 s → 1.06 s). New pinned baseline `5bd048353eaed76e95c11bb082e5a92f2ad03e36`, 156 JVM tests, adapter AAR unchanged. [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50150705310): guards, QA-06, 156 JVM, 16 SDK, 44 Python, QA-15 7/7, QA-16 7/7, QA-04 and pinned digests passed.
- 2026-12-18: [CLP-IMP-03](CLP-IMP-03.md) adds bandwidth-adaptive bitrate at the owner's request (QA-17 part E). New pinned baseline `b001fe9fbb5179f00ba64978423bffe7bfcc4eff`, 163 JVM tests, new engine JAR, full AAR and adapter AAR digests (built twice, identical). [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50241154138): guards, QA-06, 163 JVM, 16 SDK, 44 Python, QA-15 7/7, QA-16 7/7, QA-17 44/44, QA-04 (34744ac export checked against its source baseline) and pinned digests passed; the next run failed QA-17 E on timing; with the test lengthened, [the final run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50244612927) passed everything (QA-17 E settled after 2.2 s).
- 2026-12-18: [CLP-IMP-04](CLP-IMP-04.md) queues a split audio buffer whole or not at all. QA-18 found it (204,800 B of refused buffers reached the head unit). New pinned baseline `366479678c230ec7fcd9d4595babc347508c20c5`, 164 JVM tests, adapter AAR unchanged. [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50246978835): guards, QA-06, 164 JVM, 16 SDK, 44 Python, QA-15 7/7, QA-16 7/7, QA-17 44/44, QA-18 16/16, QA-04 and pinned digests passed.
- 2026-12-18: [CLP-IMP-05](CLP-IMP-05.md) maps touches into the app's content with exact integer arithmetic. QA-20 found it (6 of 2,019 points one pixel off). New pinned baseline `2d6639e1a7e543b538c2321958cd3f6dace60dfc`; engine JAR unchanged, new full AAR and adapter AAR digests (built twice, identical). [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50253807565): guards, QA-06, 165 JVM, 16 SDK, 44 Python, QA-15 to QA-21, QA-04 and pinned digests passed.
- 2026-12-18: [CLP-IMP-06](CLP-IMP-06.md) cancels a touch still down when the video pauses or the session ends. QA-21 found it (two fingers stuck after a pause, a disconnect and a close). New pinned baseline `5636a71b146057c91f74a42ef69c852bf45d7f5f`, 165 JVM tests; new engine JAR and full AAR digests (built twice, identical), adapter AAR as CLP-IMP-05. [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50253807565): QA-21 4/4 and the full regression passed.
- 2026-12-18: [CLP-IMP-07](CLP-IMP-07.md) drops video still queued when the head unit pauses, starts or resets, and asks again for a key frame whose answer was refused. QA-22 found both (old frames written after PAUSE, a frozen picture after START and after congestion). New pinned baseline `8a5e5988a60d55fcd180d74f1e914093eb9293ae`, 168 JVM tests; new engine JAR and full AAR digests (built twice, identical), adapter AAR as CLP-IMP-05. [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50259524747): guards, QA-06, 168 JVM, 16 SDK, 44 Python, QA-15 to QA-22, QA-04 and pinned digests passed.
- 2026-12-18: [CLP-IMP-08](CLP-IMP-08.md) gives a link that played a fresh retry budget. QA-30 found it (a session ended for good on its third link drop, although it had recovered from the first two). New pinned baseline `109b1f116ecda14e10d12021562168e5bb963033`, 168 JVM tests and 2 new SDK tests; engine JAR unchanged, new full AAR and adapter AAR digests (built twice, identical). [CI run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50296562660): guards, QA-06, 168 JVM, 18 SDK, 44 Python, QA-15 to QA-30, QA-04 and pinned digests passed.

## Phase dashboard

| Phase | Status | Passed / planned |
|---|---|---|
| P00 Baseline and scope | PASS | 4/4 |
| P01 Protocol and trust | IN_PROGRESS | 4/5 |
| P02 Transport and discovery | PASS | 4/4 |
| P03 Media, display and input | PASS | 9/9 |
| P04 Recovery and performance | PASS | 8/8 |
| P05 Application integration and release readiness | NOT_RUN | 0/8 |
| P06 Physical validation and stable qualification | NOT_RUN | 0/4 |

## Task register

Status values: NOT_RUN, IN_PROGRESS, PASS, FAIL, BLOCKED, N/A (approved only). Update after evidence, not on code completion alone.

| ID | Phase | Group | Status | Evidence / defect |
|---|---|---|---|---|
| QA-01 | P00 | Original integrity | PASS | [Main guard step](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49126048065/job/151117930708); complete recursive Git tree comparison; see evidence log. |
| QA-02 | P00 | Reproducible build | PASS | [3/3 independent builds and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49126386068) |
| QA-03 | P00 | Dependency verification | PASS | [Controlled HTTPS, warm cache, offline hashes and regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49127665567) |
| QA-04 | P00 | Artifact integrity | PASS | [Independent package and historical export verification](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49128437315) |
| QA-05 | P01 | Protocol encoding | PASS | [Golden vectors and 144 round-trip cases; full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49129322627) |
| QA-06 | P01 | Protocol fuzzing | PASS | [100,000/100,000 and full regression after CLP-QA06-01 correction](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49131208604) |
| QA-07 | P01 | Handshake matrix | PASS | [12 version/screen matrices, 16 SDK deadline cases and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49132921468); raw callers own deadline. |
| QA-08 | P01 | Authentication | BLOCKED | [44 synthetic cases passed (15 status, 8 denial, 12 digest, 9 notification observations)](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49139159043); cryptographic identity, expiry, replay prevention and substitution resistance not verified. |
| QA-09 | P01 | Encryption | PASS | [112 round-trip/JCA cases and documented ECB/plaintext-fallback limitations](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49135951842); no authenticated integrity claim. |
| QA-10 | P02 | USB transport | PASS | [13 read, 6 write, 2 stall/failure cases and Android accessory lifecycle](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49137110705); simulated only. |
| QA-11 | P02 | USB debugging | PASS | [6 argument rejections, 3 unavailable-tunnel retry matrices and 10 relay lifecycle cases](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49139848143); local simulation only. |
| QA-12 | P02 | Wireless debugging | PASS | [19 relay matrix cases and 6 loss/reconnect cases](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49152560375); simulated local relay only. |
| QA-13 | P02 | Native wireless | PASS | [5 TCP6 partial assembly/recovery cases, 3 setup deadlines and beacon interface/probe test](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49211821816); local simulation only. |
| QA-14 | P03 | Display matrix | PASS | [216 session negotiations and 6 fallback cases](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49212817338); simulated negotiation only; native rendering and live rotation not established. |
| QA-15 | P03 | Video integrity | PASS | [7/7 cases, 840 frames, full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50140785582); found and fixed the mid-stream reconfiguration defect ([CLP-IMP-01](CLP-IMP-01.md)); software decoder and loopback only. |
| QA-16 | P03 | Frame pacing | PASS | [7/7 cases and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50150705310); [criteria](QA-16-FRAME-PACING.md); found and fixed unbounded backlog under a slow reader (CLP-IMP-02); loopback only. |
| QA-17 | P03 | Bitrate control | PASS | [44/44 cases and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50244612927); [criteria](QA-17-BITRATE-CONTROL.md); no defect; bandwidth-adaptive bitrate added as CLP-IMP-03 and verified in part E; loopback and libx264 only. |
| QA-18 | P03 | Audio integrity | PASS | [16/16 cases and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50246978835); [criteria](QA-18-AUDIO-INTEGRITY.md); found and fixed partial delivery of refused audio buffers (CLP-IMP-04); PCM only on the wire (AAC N/A); loopback only. |
| QA-19 | P03 | A/V synchronization | PASS | [5/5 parts and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50253807565); [criteria](QA-19-AV-SYNC.md); skew ≤ 10 ms steady, slow link, pause/resume, reconnect; wireless slow link: audio up to 1.7 s late (recorded exception, owner chose no change); arrival skew on loopback only. |
| QA-20 | P03 | Touch accuracy | PASS | [1,280 touches and 10,240 fits (16,368 coordinates) equal an exact oracle](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50253807565); [criteria](QA-20-TOUCH-ACCURACY.md); found and fixed one-pixel rounding in Touch.fit (CLP-IMP-05); no physical touchscreen. |
| QA-21 | P03 | Multi-touch | PASS | [3,000 ordered events, 9 gestures, 3 interruptions, 49 key codes](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50253807565); [criteria](QA-21-MULTI-TOUCH.md); found and fixed stuck pointers after a pause, disconnect or close mid-gesture (CLP-IMP-06); app view modelled. |
| QA-22 | P03 | OEM events | PASS | [5/5 parts, 16 checks, and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50259524747); [criteria](QA-22-OEM-EVENTS.md); found and fixed stale queued video after pause/start/reset and a frozen picture after a refused key frame (CLP-IMP-07); reverse camera and OEM priority stay vehicle-only (QA-40); loopback and a decoder model only. |
| QA-23 | P04 | Session recovery | PASS | [1,000/1,000 reconnect cycles on 4 routes and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50261490180); [criteria](QA-23-SESSION-RECOVERY.md); 614 recovered with the right reason, 386 terminal never retried, no stale output, every transport closed; no defect; scripted transports. |
| QA-24 | P04 | Concurrency | PASS | [1,000/1,000 close races and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50280838778); [criteria](QA-24-CONCURRENCY.md); startup, opening, negotiation, authentication, media and backoff: one CLOSED event, every socket closed and transport released once, 0 uncaught exceptions; no defect (one test counting error corrected); loopback stream route only. |
| QA-25 | P04 | Fault injection | PASS | [10/10 fault classes and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50280838778); [criteria](QA-25-FAULT-INJECTION.md); delay, fragmentation, garbage, malformed messages, stall and listener faults recover; EOF, exhaustion, permission loss and codec failure end cleanly; 0 uncaught exceptions; no defect. |
| QA-26 | P04 | Memory leak | PASS | [Heap flat in CI and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50283001189); [criteria](QA-26-MEMORY-LEAK.md): 400 projection cycles +32 B/cycle (budget 1 KiB), a 36,000-frame session +26 B per 1,000 frames (budget 2 KiB), threads back to warm-up; series in the log; no defect; desktop JVM heap only. |
| QA-27 | P04 | Resource leak | PASS | [150 cycles over 3 routes and 5 endings and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50285298716); [criteria](QA-27-RESOURCE-LEAK.md): no library thread alive 2 s after any end; file descriptors and threads back to baseline; no defect; desktop JVM only. |
| QA-28 | P04 | Latency benchmark | PASS | [Loopback P50/P95/P99 in CI, after every earlier step passed](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50292939518); [criteria](QA-28-LATENCY.md); locally: handshake 0.7/1.2/4.5 ms, first frame 0.2/3.3/4.4 ms, frame 0.3/0.4/0.7 ms, touch 0.1/0.3/0.5 ms, reconnect 253/254/255 ms (250 ms backoff); two runs agree; CI P50 handshake 0.4 ms, frame 0.1 ms, touch 0.1 ms, reconnect 252 ms; no defect; not physical latency. |
| QA-29 | P04 | Throughput benchmark | PASS | [In CI and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50296562660): in-memory video 15 to 19 GB/s, loopback 128 KB frames 1.6 GB/s (43 to 45 % of the equivalent reference), 32 KB frames 37 to 38 %; [criteria](QA-29-THROUGHPUT.md); locally: in-memory video about 7 GB/s, loopback 32 KB frames about 70 % and 128 KB frames about 110 % of the equivalent reference socket; the first CI run failed a bound set against a non-equivalent raw socket (corrected, see the doc), audio about 190 MB/s; every frame arrived; two runs agree. No defect. |
| QA-30 | P04 | Short stress | PASS | [5 minutes, 3 lanes in CI and full regression](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50296562660): 332 faults (80 drops) all recovered, recovery P50 297 ms, heap flat (13.2 → 12.9 MB), threads 6 → 6, fds 14 → 14; [criteria](QA-30-SHORT-STRESS.md); locally: 334 seeded faults (85 link drops) all recovered, recovery P50 about 300 ms; heap flat at about 7 MB; threads and fds back to baseline. Found [CLP-IMP-08](CLP-IMP-08.md) (the third drop of a session ended it). |
| QA-31 | P05 | Combined SDK | NOT_RUN | — |
| QA-32 | P05 | Android APK build | IN_PROGRESS | [Locally](QA-32-APK-BUILD.md): consumer app with AGP 8.7.3, Gradle 8.14.3; full and adapter-only SDK each build debug, release and minified APKs, signed, manifests merged as declared, no R8 warning, only kotlin-stdlib at runtime. CI evidence pending. |
| QA-33 | P05 | R8 compatibility | IN_PROGRESS | [Locally](QA-33-R8.md): minified APKs build with no SDK keep rule; the R8-minified and obfuscated SDK (2.10 MB → 221 KB) passes the same 40-session driver as the plain one. CI evidence pending. |
| QA-34 | P05 | Android emulator | NOT_RUN | — |
| QA-35 | P05 | Permissions | NOT_RUN | — |
| QA-36 | P05 | Security audit | IN_PROGRESS | [Locally](QA-36-SECURITY-AUDIT.md): one credential found (the embedded RSA private key, fingerprint only), which blocks engine publication as before; the adapter AAR is clean; no forbidden API; protocol-mandated ECB/MD5 reported; SBOM of 43 pinned components. OSV advisories and CI evidence pending. |
| QA-37 | P05 | API compatibility | IN_PROGRESS | [Locally](QA-37-API-COMPATIBILITY.md): SDK public API additive only against release 34744ac (0 removals, 0 enum changes); engine: 4 documented SessionConfig signature removals from CLP-IMP-03 (source-compatible, engine never published); AAR layout and manifest unchanged; earlier SessionTest suites pass. CI evidence pending. |
| QA-38 | P05 | Release validation | NOT_RUN | — |
| QA-39 | P06 | Physical connections | NOT_RUN | — |
| QA-40 | P06 | Vehicle display and OEM priority | NOT_RUN | — |
| QA-41 | P06 | Vehicle audio and performance | NOT_RUN | — |
| QA-42 | P06 | Extended endurance | NOT_RUN | — |

## Resume rule

Continue the earliest incomplete phase and record the next task ID, branch, commit, run URL and blockers here. Update counts from the register; never count excluded, blocked or N/A as passes. Physical qualification cannot be completed without hardware and authorization.
