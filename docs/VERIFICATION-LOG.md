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
