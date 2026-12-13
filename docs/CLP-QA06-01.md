# CLP-QA06-01 — authorized bounds correction

2026-12-13. User authorized the specific fix after QA-06 exposed a length arithmetic overflow. Change exactly one condition in Protobuf.kt: compare declared length against the remaining bytes before addition or narrowing. The baseline a5230a6 remains intact; guard reconstructs and accepts only this exact corrected blob and checks all other original paths unchanged. The original failed run remains recorded. Re-execute the 100,000 cases with an explicit rejection regression and QA-05. Candidate digest discovery requires three independent builds and the previously pinned adapter AAR digest; the old engine/full AAR digests remain untouched until reviewed evidence is available. Then pin the new engine/full AAR digests and rerun QA-02, QA-04 and full SDK regression before merging. No credential, authentication, encoder or API change; no publication of combined artifacts.

## Candidate evidence

[Successful candidate run](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49130844653), job 151133314999: direct regression PASS; QA-05 144/144; QA-06 100,000/100,000. Three independent builds yielded identical new engine JAR and full AAR SHA-256 values, now pinned in tools/artifacts.sha256. Adapter AAR is byte-identical to its historical digest. Full regression and QA-04 were intentionally not run in discovery, and no release was published. Next run requires QA-02, QA-03, QA-05, QA-06, full regression and QA-04 with pinned digests. Acceptance remains pending.

## Final acceptance

[Full verification](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/49131208604) passed every required gate; QA-06 100,000/100,000, QA-05 144/144, three independently reproduced builds, 150 JVM + 16 SDK + 44 Python regression tests and QA-04 integrity. Two credential-dependent cases remain excluded. Exact one-line engine correction accepted; 80 other original files unchanged. No new release.
