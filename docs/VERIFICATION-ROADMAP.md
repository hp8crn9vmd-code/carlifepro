# Unified Verification and Improvement Roadmap

Version 1.0 — 2026-12-13. Shared by CarLifePro and CarLinkPro. This is a plan, not a claim of new test results. Start at P00; execute in order and keep evidence per repository. P00–P05 contain the 38 software verification groups; P06 contains four separate physical qualification groups. See [status](VERIFICATION-STATUS.md), [evidence and defect log](VERIFICATION-LOG.md), and [existing project commands](README.md).

## Scope and non-negotiable safeguards

- Test and improve the verification of the existing independent engines and SDKs. Do not modify, delete, move, rename, refactor or replace original runtime files, dependency versions, authentication, transports, codecs, APIs or native scripts. No new runtime dependencies. No forced unsupported features.
- Add test-only files under tests/, tools/ or docs/ and use separate verification branches. Existing source guard allows these paths; use an additional pre/post full-tree diff for all current files, not just its pinned original baseline. New CI may be proposed separately; do not change existing workflows without approval. Use disposable checkouts, bounded resources and synthetic media/credentials. Any runtime fix needs a separate documented approval and new baseline, never a silent exception.
- Use the current pinned toolchain and existing commands: `./project check`, `bash tests/guards.sh`, `./project build`, `./project test unit`, `./project test integration`, `./project verify`, `./project release NEW_DIR`. The last command stages locally, not publication. Current D8 and Robolectric evidence is not an AGP/R8 APK or real Android emulator test.
- Never expose, copy or exercise unapproved vendor credentials; CarLife adapter-only is the distributable boundary. Full combined CarLife package is local integrity-only; combined consumer needs separately authorized engine. ICCOA uses disposable test identities, not proof of OEM authorization. Do not distribute private data in logs.
- Stop on failure; log and isolate. Infrastructure failure (e.g. HTTP 429) is BLOCKED, not passed. Unsupported behavior is N/A only with source/capability evidence and approval. Unknown/not run is never PASS. Do not skip tests to claim success. No physical or production certification from loopback evidence.

## Strengths to preserve and improve by evidence

| Area | Existing strength | Improvement through testing |
|---|---|---|
| Both | Independent engines; common SDK shape; reproducible packaging; bounded retries and diagnostics | Full-tree guards, API/consumer tests, fault injection, recovery/resource measurement |
| CarLife | VideoSizePolicy BAIDU/AS_REQUESTED/fixed, vehicle profiles, PCM channels, metadata, TCP6, Python receiver | Display matrix including portrait, decoded all-frame and PCM comparisons, telemetry/metadata events, receiver fault tests |
| ICCOA | Trust and resume, BLE/IP/USB mux, WFD/RTSP/RTP, AAC/PCM, independent C receiver | Trust negative tests, multiple candidates, decoded media and sync, repeated receiver sessions |
| Both | MediaProjection and touch mapping | Actual Android emulator consumer, consent lifecycle, 10,000-point geometry oracle, host-controlled input |

## Phases and acceptance matrix

Each group requires reproducible command, test fixture/seed, expected and actual outcome, count, environment, commit SHA and evidence link. Counts below are targets, not historical results. Run a small smoke batch first, then the full target in bounded shards. No blanket claim that all formats or modes are supported.

### P00 — Baseline and scope

Dependency: None. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-01 | Original integrity | Verify pinned original blobs, raw SHA-256, modes and paths; run ./project check and bash tests/guards.sh; also compare the complete pre-plan tree. |
| QA-02 | Reproducible build | Three isolated builds with pinned toolchain, including clean dependency cache; compare engine/device JAR and approved AAR SHA-256 with reference, never refresh hashes to hide mismatch. |
| QA-03 | Dependency verification | Check all existing locks and toolchain digests, corrupt a disposable cached dependency and require rejection; test HTTP 429/offline handling without weakening checks. |
| QA-04 | Artifact integrity | Inspect archive entries, expected class payloads, manifest, licenses and checksums; validate ZIP/patch equivalence where applicable; prohibit credentials in staged artifacts. |

### P01 — Protocol and trust

Dependency: P00. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-05 | Protocol encoding | Golden fixtures for message types, byte order, lengths, timestamps, unknown fields and round-trip equivalence. |
| QA-06 | Protocol fuzzing | Run 100,000 seeded malformed/valid cases across parsers, bounded lengths and execution time; no unhandled crash, hang or unbounded allocation. |
| QA-07 | Handshake matrix | Cover every implemented version and supported negotiation path, missing/duplicate/out-of-order messages, rejection and timeout; report unsupported versions separately. |
| QA-08 | Authentication | Use only disposable synthetic identities; verify acceptance, denial, expiry, tamper, replay and identity substitution; never use unapproved OEM credentials. |
| QA-09 | Encryption | Check documented algorithm behavior with known-answer and round-trip fixtures, invalid lengths and tampered ciphertext; report any legacy security limitation, not a false guarantee of integrity. |

### P02 — Transport and discovery

Dependency: P01. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-10 | USB transport | Simulated duplex/mux: split and coalesced frames, short reads/writes, stalls, EOF, detach, permission denial, reattach, competing accessories. |
| QA-11 | USB debugging | Authorized localhost relay to simulated protocol peer; test unavailable tunnel, wrong port and teardown. Do not label this physical ADB validation. |
| QA-12 | Wireless debugging | Same relay matrix with simulated network loss and reconnect; physical wireless ADB deferred. |
| QA-13 | Native wireless | CarLife TCP6/beacon and peer approval; ICCOA BLE bootstrap/native IP/control/media; test partial assembly, multiple candidates, route changes, loss, timeouts and foreign peers. |

### P03 — Media, display and input

Dependency: P02. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-14 | Display matrix | Test 1280x720, 720x1280, 1024x1024, 1920x720, 1080x1920, 1920x1080; FPS 15/20/24/25/30/60; test resize/rotation and supported vs rejected/fallback negotiation. |
| QA-15 | Video integrity | Decode and compare all frames against identical encoded input, including IDR/config, long GOPs and resolution changes; distinguish intentional frame drops. |
| QA-16 | Frame pacing | Measure actual FPS, jitter, dropped frames and keyframe recovery under load; verify supported target tolerances defined before execution. |
| QA-17 | Bitrate control | Test fixed and negotiated bitrate, constrained bandwidth, queue/backpressure and recovery; mark unavailable adaptive behavior explicitly. |
| QA-18 | Audio integrity | Compare PCM samples exactly; for AAC compare decoded transmitted stream against decoded source AAC, not lossless PCM; check packet boundaries, silence, clipping, supported sample rates. |
| QA-19 | A/V synchronization | Synthetic timestamped flashes/ticks, initial delay and drift across pause/reconnect; suggested lab target p95 absolute skew <=80 ms, report actual values and exceptions. |
| QA-20 | Touch accuracy | 10,000 seeded in-bounds and out-of-bounds coordinates over display matrix; compare against independent geometry oracle, verify bars rejected and pointer IDs retained. |
| QA-21 | Multi-touch | Down/move/up/cancel, pointer changes, gestures and key events; verify ordering, no stuck pointers, accurate scaling for supported events. |
| QA-22 | OEM events | Simulate receiver pause/foreground/background/stop and resumed keyframe; verify stale outputs rejected; reverse camera and OEM priority remain vehicle-only. |

### P04 — Recovery and performance

Dependency: P03. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-23 | Session recovery | 1,000 deterministic reconnect cycles across routes and failure stages; successful eligible recovery, terminal rejection never retried, no stale output handles. |
| QA-24 | Concurrency | 1,000 cancellation/close races including startup, auth, media and backoff; resources released exactly once, no uncaught exception. |
| QA-25 | Fault injection | Seeded delay, fragmentation, EOF, stall, malformed protocol, codec failure, permission revocation, simulated resource exhaustion; bounded recovery or clean terminal state. |
| QA-26 | Memory leak | Measure heap/RSS after warmup, at repeated quiescent points, and after cleanup; require no sustained growth beyond a predeclared noise budget; retain series. |
| QA-27 | Resource leak | Compare owned threads, sockets, file descriptors, executors, codec/display lifecycle before/after; zero outstanding owned resources after bounded cleanup. |
| QA-28 | Latency benchmark | Record connect, handshake, first frame and reconnect P50/P95/P99, sample size, runner and transport; compare repeated baseline runs; do not claim physical latency. |
| QA-29 | Throughput benchmark | Measure in-memory and loopback separately, bytes/s, frames/s, CPU and RSS; compare against reference under equivalent conditions. |
| QA-30 | Short stress | Run 5–15 minute bounded stress with mixed media and failures, no crash, unbounded growth or unrecovered session; defer 2h/8h endurance to post-stable milestone. |

### P05 — Application integration and release readiness

Dependency: P04. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-31 | Combined SDK | Use a disposable consumer with both SDKs, distinct namespaces, authorized CarLife engine dependency; verify duplicate classes/resources, route selection and session isolation; never publish embedded credential. |
| QA-32 | Android APK build | Pinned AGP/Gradle consumer debug and release build; test each SDK separately then combined; verify manifests and dependencies; no production engine change. |
| QA-33 | R8 compatibility | Minified release with required keep rules, load and exercise reachable APIs; verify no missing classes or resource collisions. |
| QA-34 | Android emulator | Install and exercise consumer on supported API levels (29, 35, newer available); test real Android lifecycle and MediaProjection with consent; unavailable virtual hardware marked blocked. |
| QA-35 | Permissions | USB permission denial/revocation, MediaProjection consent/revocation, foreground service and playback restrictions; no unauthorized capture or global touch injection. |
| QA-36 | Security audit | Secret scanning with redacted evidence, dependency advisory/SBOM review, input limits, trust boundary and artifact review; unresolved credential rights block production publication. |
| QA-37 | API compatibility | Compare public JVM signatures and compile existing consumers; verify unchanged enum values/behavior, no runtime dependency upgrades or regressions. |
| QA-38 | Release validation | Stage approved artifacts, verify checksums and provenance, test clean consumer installation, license notices and documentation; do not publish a release without explicit approval. |

### P06 — Physical validation and stable qualification

Dependency: P05. Gate: every applicable row PASS with evidence, any N/A approved with justification; blockers prevent phase completion.

| ID | Test group | Acceptance / method |
|---|---|---|
| QA-39 | Physical connections | Authorized Android phone and compatible head unit; USB AOA without debugging, USB debugging, wireless debugging and native wireless where supported; record actual route and consent. |
| QA-40 | Vehicle display and OEM priority | Parked vehicle: verify negotiated vs visible viewport, portrait/landscape, touch calibration, OEM overlay/reverse camera priority and safe return. No forced OEM bypass. |
| QA-41 | Vehicle audio and performance | Real playback, supported call/assistant paths, A/V skew, latency, CPU/RAM, battery, temperature, disconnect/recovery; record unsupported features. |
| QA-42 | Extended endurance | Only after stable candidate: 2h then 8h sessions on authorized equipment, repeat disconnects, no persistent leaks or unsafe behavior. |

## Execution order, tracking and gates

1. Read local status and log; resume the first incomplete phase, never restart verified groups without reason. Pin source SHA, toolchain, test scope and acceptance thresholds before each run.
2. Preserve historical evidence separately from new acceptance. Record exact test totals, passed, failed, skipped, blocked and N/A. Retry only transient infrastructure failures with evidence; do not overwrite failed runs.
3. Use one verification branch/PR per phase or small batch. Only merge additive test/docs changes after full original-file and artifact equivalence, existing regression tests and applicable new groups pass. Do not publish artifacts as part of this plan.
4. Update status and log together, include run links and defect IDs; retain redacted reports, machine-readable JUnit/JSON where practical and checksums for evidence. No secret data in reports.
5. Performance: compare equivalent workloads/toolchains/runners; record at least three baseline repetitions and establish noise budget before candidates. Suggested investigation trigger >10% median/p95 regression after accounting for noise; no fabricated absolute device targets. Physical latency, power and temperature are P06 only.
6. Progress = PASS count / 42 total planned groups, reported separately for software (38) and physical (4); N/A tracked separately and never counted as PASS. Completion requires all applicable groups and explicit approval for N/A. Software PASS does not mean production readiness. Phase completion requires all gates including approval for any exceptions.

## Reference files

- [Existing SDK verification](../sdk/VERIFICATION.md), [test map](../tests/README.md), [artifact hashes](../tools/artifacts.sha256), [source guard](../tools/originals.py), [CI](../.github/workflows/sdk.yml).
- [CarLifePro](https://github.com/hp8crn9vmd-code/carlifepro) and [CarLinkPro](https://github.com/hp8crn9vmd-code/carlinkpro). Keep roadmap text identical in both; status and logs are repository-specific.
