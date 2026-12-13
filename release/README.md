# Release staging

Run `./project release` to create a new directory under `release/out/`, or supply a new destination explicitly. The command checks original sources and build digests, runs the test groups, then copies the approved files. Existing destinations are rejected.

```sh
./project release /tmp/sdk-release
(cd /tmp/sdk-release && sha256sum --check SHA256SUMS)
```

Each staged directory contains one SDK AAR, a root LICENSE, the original SDK README and VERIFICATION files, the project's provenance material, and SHA256SUMS. The checksum file uses relative paths and covers all other staged files. Native build output paths and packaging remain unchanged. No dependency cache, test keys, compiler or source tree is staged.

The AAR is selected by [the project-specific target](../tools/targets.sh). Follow [the test and artifact notes](../tests/README.md) for its runtime dependencies and validation scope. The existing guides refer to paths in the source checkout. Preserve all applicable notices and meet the upstream source distribution obligations before any external distribution.

The workflow uses a separate temporary destination. Only a manual run uploads that directory to GitHub Actions. Public releases are managed separately.
