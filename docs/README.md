# SDK project commands

Run these commands at the repository root. The same commands work in CarLifePro and CarLinkPro. The [original SDK guide](../sdk/README.md), engine directories, native scripts, dependency locks and tests stay at their original paths.

| Command | What runs |
| --- | --- |
| `./project check` | Check the pinned original files in HEAD, the index and the working tree. Fail on changed bytes, executable modes, missing inputs or unexpected source paths. |
| `./project hashes` | Check originals and print a SHA-256 manifest suitable for `sha256sum -c`. |
| `./project build [DIR]` | Build the SDK, check reference JAR and AAR digests and stage the distributable AAR and checksums. |
| `./project test unit` | Run the original engine tests under the [test policy](../tests/README.md). |
| `./project test integration` | Build and run the packaged receiver and Android suites. A native build may also run its own unit tests. |
| `./project test` | Run the unit and integration groups together. |
| `./project verify` | Include extended checks and recheck the original files and compiled artifacts. |
| `./project release [DIR]` | Require verification, then stage the [release files](../release/README.md) locally. |

Use a full Git checkout with the baseline commit from [tools/targets.sh](../tools/targets.sh). Builds run in a temporary directory from the committed tree. The original scripts see their usual relative paths. A local dependency cache, if present, is copied into the temporary directory. No existing output is reused as a build input. Each explicit DIR must be new. Without DIR the command prints a fresh location under `release/out/`.

## Toolchain

Use Linux, Bash, Git, GNU coreutils, curl, unzip, Python 3.10+, JDK 21, Kotlin CLI 2.1.20 and FFmpeg with libx264. The existing scripts verify the Android API 35 revision 2 platform. They can download it when ANDROID_HOME is unset. Allow loopback sockets for receiver tests and downloads for missing dependencies. See [tests](../tests/README.md) for repository-specific prerequisites.

## Compatibility policy

The source guard compares raw file contents with the original Git blob IDs. The build guard checks [reference artifact hashes](../tools/artifacts.sha256) from the unmodified build. A mismatch or test failure stops staging. Check the toolchain, cache and actual source differences before investigating a regression. Do not refresh the reference values to make a failure pass.

The read-only [Actions workflow](../.github/workflows/sdk.yml) verifies pull requests and pushes to main and standardization branches. It stages the same release directory as a local run. A manual dispatch retains the verified output as a workflow artifact for seven days. It does not publish a public release, create a tag or update a branch.
