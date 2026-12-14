# CarLifePro — Evidence and defect register

[Roadmap](VERIFICATION-ROADMAP.md) | [Status](VERIFICATION-STATUS.md)

## Historical checkpoint (not new roadmap acceptance)

| Date | Source | Observation |
|---|---|---|
| 2026-12-13 | [Pre-merge run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49122014373) and [main run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49123558250) | Main verification passed: 150 JVM, 16 SDK, 44 Python. Two credential-dependent tests explicitly excluded. JAR, full AAR (local only), adapter AAR hashes match. |

## Known limitations / blockers

| ID | Scope | State | Description / next action |
|---|---|---|---|
| LIM-001 | QA-08, QA-36, P06 | OPEN | Embedded baseline credential rights not established; two tests excluded. Use only synthetic fixtures and separately authorized engine; production distribution blocked. |
| LIM-002 | QA-31–35 | OPEN | Existing D8/Robolectric checks are not a full AGP/R8 APK install on Android system emulator. |
| LIM-003 | P06 | BLOCKED | Physical phone/receiver/vehicle and authorized test environment required; no physical claims. |
| INF-001 | QA-03 | RESOLVED in rerun | HTTP 429 interrupted initial CI download; subsequent run passed. Keep retry/cache improvement separate from runtime. |

## New execution records

### QA-14 — Display negotiation and orientation matrix, 2026-12-14 UTC

- Candidate `dd7c6a718fe206ea28fa9670f09842dbed654a48`, [successful run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49212817338), job 151396251738: 216/216 session negotiation cases and 6/6 missing-dimension fallback cases. Existing regression passed (150 JVM, 16 SDK, 44 Python; two credential-dependent exclusions retained). Original guard and pinned artifact checks passed.
- Default BAIDU tiers remain landscape; AS_REQUESTED rounds down to multiples of 16. Repeated INIT retains negotiated dimensions, fresh sessions can negotiate a new size. Default 60-fps request falls back to 30; a fixed 60-fps policy does not prove receiver support. No physical encoding, rendering, full-screen or vehicle compatibility claim. No runtime change or new release. QA-14 PASS at negotiation scope; P03 1/9; total 13/42. QA-08 remains blocked. Next independent gate QA-15.

### QA-13 — Native wireless transport and discovery, 2026-12-14 UTC

- Candidate `91b377889c803f8513b824055f7501a9359ea783`, [successful run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49211821816), job 151393048582: 5/5 TCP6 partial assembly, competing peers, fresh link, framing and all-channel loss cases; 3/3 incomplete TCP6 deadlines; beacon interface disappearance/replacement and probe response passed. Full existing regression passed (150 JVM, 16 SDK, 44 Python; two credential-dependent exclusions retained; QA-06 passed again). Original guard and existing artifact verification passed.
- Local TCP6/UDP simulation, not physical Wi-Fi or car interoperability. No production runtime or artifact digest changes; no new release. QA-13 PASS at simulated scope; P02 4/4, total 12/42; QA-08 remains blocked; next independent gate QA-14.

### QA-12 — Wireless debugging relay recovery, 2026-12-13 UTC

- Candidate `898989c4141140ca9e33c5debb678e6fd6db1410`, [successful run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49152560375), job 151202565042. Six invalid argument rejections, three unavailable-tunnel retry matrices, ten protocol-specific relay lifecycle cases and six partial-frame loss, fresh reconnection and retry exhaustion cases passed (25/25). Exact LOST retry events, terminal reasons and EOF cleanup verified. Existing regression passed (150 JVM, 16 SDK, 44 Python; two credential-dependent exclusions retained; QA-06 passed again). Original guard and pinned artifact checks passed. Conditional gates not executed are not counted again.
- Local simulated TCP relay interruption only: no physical wireless ADB, radio, phone or vehicle verification. No production runtime or artifact digest changes; no new release. QA-12 PASS; P02 3/4; total 11/42. QA-08 remains blocked. Next independent gate QA-13.

### QA-11 — Authorized USB debugging relay, 2026-12-13 UTC

- Candidate `583829ec7acfb423bea41d4fc4d59ab0952eec22`, [successful run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49139848143), job 151161982970. Six invalid argument rejections, three unavailable-tunnel retry matrices and ten protocol-specific localhost relay cases passed (fragmented greeting/exit, silent peer and cancellation). Existing full regression passed (150 JVM, 16 SDK, 44 Python; two credential-dependent exclusions retained; QA-06 passed again). Original guard and pinned artifact verification passed. Conditional gates not executed are not counted again.
- No physical ADB daemon, cable or vehicle verification. No production runtime changes, artifact digest changes or new release. QA-11 PASS at local relay scope; P02 2/4, total 10/42. QA-08 remains blocked. Next independent gate QA-12.

### QA-08 — Supplementary trust-boundary evidence, 2026-12-13 UTC

- Candidate `3cf9f54edb13f92ef3dbe73d047a22eada0fad17`, [successful run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49139159043), job 151159807637: 15/15 status dispatch, 8/8 SDK denial, 12/12 synthetic identity-field and independent MD5 digest comparisons, 9/9 repeated/delayed/new-session notification observations. Full existing regression (150 JVM, 16 SDK, 44 Python) and QA-06 passed again; two credential-dependent cases excluded.
- Status callbacks are not authenticated peer identity or freshness decisions. The pure V2 digest test is algorithm agreement only. Repeated, delayed and different-session notifications are forwarded. No credential-dependent operations, vendor signing, real receiver verification or new security protocol. No engine, SDK, artifact hash changes or new release.
- QA-08 remains BLOCKED (no acceptance credit); completing the gate requires authorized protocol-compatible synthetic identity/receiver evidence or a separately authorized security redesign and appropriate receiver support. P01 4/5, overall 9/42; next independent gate QA-11.

### QA-10 — Simulated USB transport, 2026-12-13 UTC

- Candidate `feb5bcffca336ed6837b8268e6711eefc014ad94`, [successful run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49137110705), job 151153312965. 13/13 short-read/coalesced framing and EOF cases, 6/6 whole/chunked split-write cases, 2/2 stall/resume/injected failure cases; Android Robolectric competing-accessory selection, isolated permissions, denial, detach and reattach passed. Full regression 150 JVM, 16 SDK, 44 Python passed; two credential-dependent cases excluded, QA-06 passed again.
- No physical AOA, cable or vehicle verification; simulated underlying segmented writes respect OutputStream contract. No original runtime changes or new release. QA-08 remains blocked. QA-10 PASS, P02 1/4, total 9/42; next QA-11.

### QA-09 — Encryption verification, 2026-12-13 UTC

- Candidate `28708470a5ceae7c2b57783abea6054fbd694ec9`; [successful Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49135951842), job 151149632128. 112/112 independent JCA agreement, body/header and round-trip cases passed using a disposable RSA peer. Legacy AES-ECB exposes repeated blocks; decryption failures return the original plaintext-compatible body. The behavior is documented and tested, not an authenticated integrity or replay-prevention guarantee. Full regression passed (150 JVM, 16 SDK, 44 Python); two credential-dependent cases excluded; QA-06 passed. QA-08 remains blocked.
- No OEM credential operations, physical compatibility claims, runtime changes, artifact digest changes or new release. Conditional gates not run are not counted again. QA-09 PASS for documented algorithm behavior; P01 4/5; overall 8/42. Next independent gate QA-10.

### QA-08 — Partial synthetic authentication boundary evidence, 2026-12-13 UTC

- Candidate `26d0d708a2a46be64df558cacdeacc1338b4ae2c`; [completed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49134792124), job 151145938147. 15 synthetic result dispatch and 8 SDK denial/no-retry/cleanup cases passed. Full regression passed: 150 JVM, 16 SDK, 44 Python; QA-06 passed again; two credential-dependent tests explicitly excluded. Positive status is a peer assertion, not verified identity. Credential-dependent acceptance, expiry, replay and substitution remain unverified; QA-08 BLOCKED and receives no acceptance credit.
- No physical vehicle or OEM credential verification. No runtime or digest changes; no new release. Conditional QA steps and manual upload skipped as configured. P01 3/5; overall 7/42. Independent QA-09 may proceed with synthetic fixtures while the blocker remains recorded.

### QA-07 — SDK lifecycle ownership verified, 2026-12-13 UTC

- Candidate `b51d57ba7ad99f3027098acd97a0be22bc49b647`; [completed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49132921468), job 151139998468. All 12 version/screen matrices and 16 SDK lifecycle deadline, retry, cleanup and explicit-disconnect cases passed; invalid timeout bounds rejected. QA-06 passed; full regression 150 JVM, 16 SDK, 44 Python passed, two credential-dependent cases excluded. Original guard and pinned build hashes passed.
- CLP-QA07-01 resolved at the documented SDK boundary, without changing runtime code. Previous failed raw-engine test retained: direct callers must own deadlines; raw USB_AOA/TCP6 silence does not close the session. SDK already bounds greeting and first-video phases independently (default 30 seconds, configurable 100–120000 ms); four simulated transport modes tested. Future versions syntactically accepted are not interoperability claims. No physical tests, no new release. QA-02, QA-04, QA-05 and manual upload conditionally skipped. QA-07 PASS for SDK; total 7/42; next QA-08.

### QA-07 — Handshake matrix, deadline gate failed, 2026-12-13 UTC

- Candidate `8981d035b43c2e71b7be685f22ecea5c8417aacf`, branch `standardize/qa07-handshake-matrix`; [Actions evidence](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49132125292), job 151137425899. All 12 representative version/screen matrices passed (1.0, 2.0, 2.1, 3.1, 3.2, 4.0 with screen on/off), including malformed, duplicate and changed greetings. Future version 999.0 was syntactically accepted; this does not establish actual support. QA-06 and existing full SDK regression also passed before QA-07.
- **CLP-QA07-01:** USB_AOA and WIFI_TCP6 both remained open without a greeting at a synthetic 10-second elapsed monotonic time. No connection/video was reported. Existing silenceCheck logs silence but does not terminate the session. The 10-second deadline is a local test policy, not an OEM protocol requirement. Need explicit design approval on timeout ownership, cancellation/retry mapping and configurable deadline; avoid rejecting slow legitimate head units or modifying established negotiation behavior. No physical compatibility claim. Failed candidate isolated; only documentation committed to main, no additional runtime changes. Acceptance remains 6/42.

### QA-06 — CLP-QA06-01 resolved and accepted, 2026-12-13 UTC

- User authorized precisely one engine condition correction. Candidate `bfc1ccbb04ba693b0e8cad596937a6a52a7bc5e9`; [full successful verification](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49131208604), job 151134500919. The pinned original snapshot remains unchanged. Guard verifies 80 original files plus the exact approved replacement; independent comparison confirms only one engine line changed. First candidate discovery run 49130844653 reproduced new digests in 3/3 builds; final run pinned and revalidated them. Earlier failed run remains documented.
- QA-02 3/3 fresh builds passed; QA-03 controlled HTTPS/dependency safeguards passed; QA-05 144/144; explicit defect regression passed; QA-06 100,000/100,000, five groups of 20,000, zero failed. Existing regression: 150 JVM, 16 SDK, 44 Python, zero failures, two credential-dependent cases explicitly excluded. QA-04 archive, staging, historical adapter/ZIP/Patch and checksums passed. Manual upload skipped; no new release. Historical adapter is byte-identical. New combined artifacts remain local-only.
- QA-06 PASS; P00 revalidated; P01 2/5; total 6/42. No claim of physical interoperability or comprehensive security certification. Next QA-07.

### QA-06 — Protocol fuzzing, failed 2026-12-13 UTC

- Candidate `ae9223b559d6d46aed3a5be5d848bb5cc378fc86`; branch `standardize/qa06-protocol-fuzz`; [failed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49129973296), job 151130531232. Seed 20261213; 100,000 attempts; 95,000 passed; 5,000 failed. Groups: valid wire 20,000/20,000; malformed wire 20,000/20,000; valid protobuf 20,000/20,000; malformed protobuf 15,000/20,000; incremental frames 20,000/20,000.
- **CLP-QA06-01**: Repeated malformed-length test exposes an uncaught IllegalArgumentException from protobuf length handling. Source inspection of Protobuf.kt lines 91–94 identifies signed addition overflow in the length check before conversion to Int and slicing. The 5,000 failures repeat one targeted defect class, not 5,000 distinct defects. No evidence of remote exploitation or physical vehicle impact.
- Proposed correction, subject to explicit source-change approval: validate length against remaining bytes before narrowing or adding. Preserve original snapshot and existing golden fixtures. Rerun all 100,000 cases and full regression; review new artifact digests if an authorized correction changes compiled payload. Do not suppress exceptions or weaken acceptance. Failed candidate remains isolated; only failure documentation added to main. SDK regression in this run did not execute after failed fuzz gate. No original files changed. Acceptance remains 5/42.

### QA-05 — Protocol encoding, completed 2026-12-13 UTC

- Candidate `4fd0ace1ab9fbeea2445e6932b7233bf2ee6989a`; [completed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49129322627), job 151128420785. Synthetic literal golden vectors passed for headers, protobuf, unknown fields, limits and timestamps. 144 round-trip/fragmentation cases across six channels passed. Full existing SDK regression and original-file guard passed.
- Representative implemented wire paths only; no physical receiver or OEM credential verification. Two existing credential-dependent regression cases remain excluded. QA-02, QA-04 and manual artifact upload were conditionally skipped, not counted as new passes. Only additive tests/docs and CI wiring changed; QA-05 PASS. Next QA-06.

### QA-04 — Artifact integrity, completed 2026-12-13 UTC

- Candidate `47ce6ce77858b9e88ca8d10bf5e9a26157c0071a`; [completed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49128437315), job 151125587555. Existing SDK regression and staging succeeded, followed by independent clean build and adapter compilation. Archive layout, CRC, manifest, class/resource payloads, Kotlin metadata, duplicate detection and rebuilt/staged AAR equality checks passed.
- Exact stage allowlist, license/provenance file equality, complete SHA-256 coverage and focused credential-marker checks passed. Local combined engine AAR excluded from staging; adapter-only AAR matched the historical published artifact. Historical ZIP, Patch and AAR digests matched pinned references, ZIP source checksums and file modes matched, patch applied to a disposable baseline index and reversed to its exact original tree.
- QA-04 PASS; P00 4/4. No comprehensive secret or legal certification claimed; existing credential authorization limitations remain. No new release published. QA-02 repeated-build and manual upload steps skipped by design, not new passes. Next: P01 / QA-05.

### QA-03 — Dependency verification, completed 2026-12-13 UTC

- Candidate `7d32e84e3f698908650f3eb5d9a974c7515bd993`, [completed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49127665567), job 151123132949. Ubuntu 24.04, existing pinned toolchain and unchanged dependency locks. Warm Actions cache restored successfully and SHA-256/offline completeness checks passed. Prior QA-02 cold-cache build evidence remains applicable.
- Commands: python3 tests/test_dependency_cache.py (6/6); python3 tests/test_dependency_rate_limit.py (3/3). Real curl against controlled loopback HTTPS: 429, 429, 200 recovered with verified dependency; six 429 responses exhausted retry budget and left no partial file; recovery with invalid SHA-256 was rejected. Retry-After spacing assertions passed. No external rate-limit traffic generated. This proves tested retry behavior, not permanent availability of third-party servers.
- Full regression passed: 150 JVM (two pre-existing credential-dependent cases excluded), 16 SDK, 44 Python; all three artifact reference digests match. Original guard 81/81. Candidate changed only CI and added test/docs; no runtime code, dependency versions, credential or engine changes. QA-02 and manual artifact upload steps were conditionally skipped by design, not counted as new passes; QA-02 was previously independently accepted.
- QA-03 PASS. Next: QA-04 artifact integrity. No production release or physical validation claimed.

### QA-02 — Reproducible build, 2026-12-13 UTC

- Candidate `333b93b60382a68a0b284c3899952d56b7d2e08f`, [completed Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49126386068), job 151119010050. Three independent Git archives, first cold dependency cache, second and third isolated copies of verified dependencies. JDK 21, Kotlin CLI 2.1.20, API 35 r02. Command: bash tests/qa02-reproducible-build.sh.
- All three runs emitted identical digests: engine JAR 9a23a0726082bfc1fcf71817eecfa4ed9e6534eb24085179e5e6b9ffa88069f4; local-only full AAR d5756e81149cc5d88ab6a08a169ed035951007fc366df30bca24e4df9120e6b3; adapter AAR 6862908434307c61fb0a98b62d49a4b43802fd6bcd1f964666e3cea95b6554c5. Original raw-file hash manifests unchanged, 81/81, no runtime changes. Full regression passed: 150 JVM (two pre-existing credential-dependent cases explicitly excluded), 16 SDK, 44 Python and six cache tests.
- QA-02 PASS. QA-03 warm cache restore also evidenced by the same run, with offline completeness and SHA-256 validation. Controlled HTTP 429 test still pending; QA-03 remains IN_PROGRESS. No package publication, no vehicle validation.

### QA-01 — Original integrity, 2026-12-13 UTC

- Reviewed main commit: `25fa745db0c8c44ee293b92f1d525fbc2d6db1d3`; immutable original baseline: `a5230a6eee98155a4bae172ee77af47254a149d6`; pre-roadmap tree: `bb1507cb290fb0b5e921d02d8e500920b77b48d5`; roadmap publication checkpoint: `991b21c410deb8ea06253c32fcbe1b4247cda021`.
- Independent GitHub recursive tree comparison (all entries, no truncation): original 81/81 paths retain identical blob IDs, Git modes and types; zero missing or modified originals. Pre-roadmap 92 files: zero missing, one approved CI-only modification (.github/workflows/sdk.yml), six additions. Roadmap checkpoint 95 files: zero missing, three modified paths (approved CI workflow and the status/log documents), three added test/tool/docs files. No runtime, engine, SDK, native script or dependency-lock changes.
- [Main guard step](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49126048065/job/151117930708) reported success on this exact commit. The unchanged tests/guards.sh runs ./project check and ./project hashes piped to sha256sum --check --quiet. The original guard compares HEAD, index, raw file Git blob hashes and executable modes against the pinned baseline; SHA-256 is generated from raw bytes and rechecked. Negative cases reject existing staging directory, unknown command, altered executable bit, unexpected SDK source and changed SDK manifest using a disposable index. [Prior completed candidate verification](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49125528838) also passed the guards.
- Acceptance: QA-01 PASS, no exclusions for this group. Overall main workflow was still running at observation; this is a completed guard-step result, not an assertion that the entire run passed. Existing credential-related limitations remain unchanged. Next: QA-02, three independent reproducible builds under pinned toolchain; QA-03 remains in progress.

### QA-03 — Initial infrastructure mitigation, 2026-12-13 UTC

- Tested source: `8cb5e0c4b6db122b41bacff94691caffd57ecb29`; branch: standardize/qa03-dependency-resilience; [successful Actions run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49125528838). [Previous main run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49124847736) also passed.
- Ubuntu 24.04, existing JDK 21/Kotlin 2.1.20 toolchain. Six new cache unit checks passed; cold cache populated and verified using pinned SHA-256; offline dependency completeness check passed; cache save succeeded.
- Existing regression results: 150 JVM, 16 SDK, 44 Python; two pre-existing credential-dependent exclusions; all three reference artifact digests match. Original guard passed for 81/81 baseline files. Candidate comparison: one CI workflow modified, three test/tool/docs files added; no runtime or original dependency changes.
- Outcome: initial mitigation PASS; overall QA-03 IN_PROGRESS. A warm cache restore and controlled actual HTTP 429 retry test are not yet evidenced. Cache save on a feature branch does not establish cache reuse on main. No production or physical validation claimed.

Append one record per attempt; preserve prior failures and exact results.

- Record ID / UTC timestamp / QA ID / phase:
- Repository SHA / baseline SHA / branch / PR:
- Environment (OS, CPU, JDK, Kotlin, Android, tools, hardware or simulator):
- Command / seed / fixture / predeclared criteria:
- Expected / actual / totals (pass, fail, skip, blocked, N/A) / measurements:
- Original-file diff and artifact hashes:
- Run URL / redacted report path / evidence digest:
- Outcome / defect reference / next action:

## Defect template

DEF-YYYYMMDD-NNN | QA ID | severity (critical/high/medium/low) | reproducible steps | expected/actual | evidence | affected scope | root cause (unknown until proven) | proposed fix | approval required? | retest | status. Never alter the original engine or SDK to make a test pass without separate approval.
