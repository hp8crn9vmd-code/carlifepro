# SDK-only export verification

Run on 2026-12-13 UTC. The SDK sources and tests came from local CarLifePro commit `34744ac2f08e5c538a1c74c90a49c774f9ebb1d9`. Its baseline was `5d4771fe8bada282811923c26fdabe65f769bbb1`.

## Export integrity

All 19 SDK additions, including executable flags, match their source Git objects. The remaining entries contain only the export guide, notices, licenses, reports and file checksums. The export excludes all 47 baseline files. Neither the ZIP nor the patch contains an engine, AAR, JAR, test fixture implementation, build cache or dependency binary.

The Git patch was checked, applied to an index loaded from the baseline, then reversed. The applied SDK files matched the ZIP by path, file mode and Git blob ID. The original 47 entries stayed identical and reversing the patch restored the exact baseline tree. The ZIP was tested for decompression errors. The checksum list covers every exported file except itself.

Checks on the patch, uncompressed ZIP contents and optional adapter AAR entries found no copy of the baseline credential, private-key headers, common token patterns or long encoded key material. These checks complement the path and class allowlists. They are not a security certification.

## Adapter-only build and tests

The exact build commands in the export guide were exercised with Kotlin CLI 2.1.20, JDK 21, Android API 35 revision 2 and an external engine JAR. The standalone compilation produced the same classes.jar as the original SDK build. Repeating the documented build reproduced the same adapter AAR. The adapter contains the manifest, an empty R.txt and classes.jar with 36 SDK classes and module metadata. There are no original engine classes. Its engine must be supplied separately.

| Artifact | SHA-256 |
| --- | --- |
| Adapter-only AAR | `6862908434307c61fb0a98b62d49a4b43802fd6bcd1f964666e3cea95b6554c5` |
| SDK classes.jar | `c10c11e9fe8139d1c9e0e2e86590affe19f40086967bb67fe1ca8af790ece10b` |

Release D8 passed with the external engine. All 16 integration and regression tests passed in the guide run. See [the run log](adapter-test.log). Only the test launcher classpath and AAR path were adapted for this packaging layout. The three Kotlin test files and the protocol engine were unchanged. The receiver uses synthetic version 2 challenges, with no use of the embedded RSA credential. The USB transport and two debug modes were exercised through local stream simulations, native TCP6 through loopback, and Android services through Robolectric.

[Prior verification](VERIFICATION-34744ac.md) and the historical combined-build checksums describe a different artifact. Those files provide provenance, not a download of the original full AAR. No vehicle, physical USB, radio, ADB connection, device-side encoder or OEM interoperability has been verified here.
