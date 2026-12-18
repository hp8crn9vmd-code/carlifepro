# QA-38 — Release validation

`tests/qa38-release.sh` stages a release candidate and validates it. It runs on every CI run, after QA-37, and keeps the staged candidate as the `qa38-release-candidate` workflow artifact for 14 days. **It publishes nothing.** It creates no GitHub release, tag or package. Publication needs the owner's explicit approval.

## What is staged

Only the adapter-only AAR can be published. The engine JAR and the full AAR embed a credential whose authorization is unconfirmed (QA-08; QA-36 fingerprint `54979e94c99b`). They are built and their digests are recorded in the provenance as excluded, but they are not staged.

`CarLifePro-<commit>/` holds 9 files:

| File | Content |
| --- | --- |
| `CarLifePro-adapter-only-<commit>.aar` | The SDK, package `carlife.phone.sdk` (36 classes) |
| `INTEGRATION.md` | The integration guide |
| `NOTICE`, `licenses/GPL-3.0.txt`, `licenses/FT-LICENSE.txt`, `licenses/FT-NOTICE.txt` | License notices, copied unchanged from `sdk/` |
| `provenance.json` | Source repository, commit, tree and pinned baseline; kotlinc, JDK, Python and OS; SHA-256 of every dependency in `sdk/.deps`; reproducibility; the excluded artifacts and why |
| `README.md` | What the candidate is and is not |
| `SHA256SUMS` | Every other file |

## Checks

| Check | Method |
| --- | --- |
| Reproducible | Two builds from clean `git archive` trees are byte-identical and match `tools/artifacts.sha256` |
| Checksums | `sha256sum -c SHA256SUMS` inside the staged directory |
| Provenance | The subject digest equals the staged AAR and the pinned digest; the commit is HEAD; every listed dependency digest is recomputed |
| AAR contents | Exactly `AndroidManifest.xml`, `R.txt` and `classes.jar`; every class under `carlife/phone/sdk/` (no engine class); no permission in the manifest |
| Secrets | The QA-36 scanner with no acknowledgements over the AAR, README and provenance |
| Licenses | NOTICE names GPL-3.0; `licenses/GPL-3.0.txt` is byte-identical to the repository `LICENSE`; the FT Apache-2.0 license and notice are present |
| Clean consumer install | The QA-32 consumer with an empty Gradle home, the staged AAR and the consumer's own engine JAR builds a signed debug APK whose dex holds every staged class |
| Documentation | Every relative link in every tracked Markdown file resolves. The 4 Kotlin snippets of `docs/INTEGRATION.md` and `sdk/README.md` compile against the staged SDK |

## Result

Locally: **PASS**. Two builds were identical. 9 files were staged, with 30 dependency digests in the provenance and 36 classes in the AAR. There were 0 secret findings. The consumer APK held all 36 classes. Links in 61 Markdown files resolved and all 4 snippets compiled. The local consumer build reused a warm Gradle cache because Maven Central rate-limits this environment. CI uses an empty one.

**PASS in CI** ([run 50332198244](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50332198244), candidate `8b2375b`): two clean builds identical; 9 files staged; 43 dependency digests in the provenance verified; 36 classes, all `carlife.phone.sdk`; no permission; 0 secret findings; license files present; the consumer built from an empty Gradle home holds all 36 classes; links in 62 Markdown files resolve and the 4 snippets compile. Nothing was published.
