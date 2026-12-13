# CarLifePro publication check, 2026-12-13 UTC

**Publication held for redistribution confirmation.** The [public repository](https://github.com/hp8crn9vmd-code/carlifepro) reported API push permission and an unprotected main branch. Command-line Git could read the branch but could not authenticate for a push dry run. No commits, refs, release files, or credentials were uploaded.

## Revision evidence

| Item | Verified value |
| --- | --- |
| GitHub main, confirmed by Git and GitHub API | `5d4771fe8bada282811923c26fdabe65f769bbb1` |
| GitHub main tree | `e4edd6abe3c4b3aeca586c34a3e3772b8b6e213c` |
| Local prerequisite | `7442e1419a5eecc42afb7822b2ab15949fe1d416` |
| Local candidate | `34744ac2f08e5c538a1c74c90a49c774f9ebb1d9` |
| Candidate tree | `1de51abaa25bce4703887045292c38a6f66d4732` |
| Rebuilt AAR SHA-256 | `d5756e81149cc5d88ab6a08a169ed035951007fc366df30bca24e4df9120e6b3` |
| Original and packaged engine JAR SHA-256 | `9a23a0726082bfc1fcf71817eecfa4ed9e6534eb24085179e5e6b9ffa88069f4` |

GitHub returned HTTP 422 for the candidate commit lookup. The two local commits form a fast-forward from the checked remote tip. Both local commit object hashes, Git integrity and the diff check passed. All 47 original tracked paths retained identical Git object IDs and modes. All 19 additions are under sdk/.

## Verification performed locally

Clean detached worktrees were used for both revisions. The original JVM engine was compiled separately with Kotlin CLI 2.1.20 on JDK 21, JVM target 17. The SDK build used that fresh JAR, Android API 35 revision 2 and the repository's package checks. The new AAR matches the earlier archive hash. The engine JAR in the new AAR is byte-for-byte identical to a separate compilation of the remote baseline, including all 119 classes.

| Scope | Result |
| --- | --- |
| Original JVM tests on unchanged candidate | 150 passed, two RSA cases excluded |
| Original RSA tests with an isolated, ephemeral test credential | 2 passed, simulated only |
| Packaged SDK tests | 16 passed including Robolectric API 35, loopback transport, recovery and FFmpeg checks |
| Python head-unit emulator suite | 44 passed |
| Consumer compatibility | Original APIs and both SDKs compiled together. Endpoint smoke test, duplicate check and combined D8 passed |
| Android bytecode conversion | Release D8 passed at minimum API 29 |

The RSA fixture supplied a newly generated throwaway key only to the two original tests in a separate test process. The original source files and AAR were unchanged. No claim is made about the operating validity or authorization of the embedded key. The receiver tests used synthetic version 2 challenges. USB streams, reverse forwards, wireless TCP6 and Android components were simulated. No Android system emulator, physical USB, ADB, radio handoff, OEM credentials, production head unit or vehicle interoperability were validated in this check.

## Publication condition

The [original import](https://github.com/hp8crn9vmd-code/carlifepro/commit/c3abf30c0fa46b9df35d19579025985e12962a69) identifies GPL-3.0 HeadSwap derivatives, Apache-2.0 FT adaptations and a copied Bridge emulator. The upstream [HeadSwap license](https://github.com/YegorkaPomidorka/headswap/blob/HEAD/LICENSE) and [FT license](https://github.com/OneAboveAll1964/ft-app/blob/9a01b9e/LICENSE) were checked. The candidate lacks the referenced LICENSE, NOTICE and licenses/FT-LICENSE.txt. The original HuAuth.kt explicitly states that credential provenance and authorization are unverified. The SDK additions contain no copy of the literal. The original engine included in the AAR does contain it. Keep the AAR and source bundle out of distribution until these rights and obligations are resolved. Confirm authorization without supplying any key material.
