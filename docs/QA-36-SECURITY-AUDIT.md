# QA-36 — Security audit

`tests/qa36-security.sh` builds the current SDK, checks its pinned digests, then runs four checks.

## 1. Secret scan with redacted evidence

`tests/qa36_secrets.py` scans every tracked file and the built engine JAR, full AAR and adapter AAR (class files through their constant pools, nested JARs included). It looks for:

* private keys;
* cloud and GitHub tokens;
* values assigned to secret-like names;
* long high-entropy literals.

It never prints a value. Each finding is shown as its location, kind, length and the first 12 hex digits of its SHA-256. Every finding must be acknowledged with a reason in `tests/qa36-acknowledged.txt`. A stale acknowledgement also fails, so the list stays exact. The adapter AAR is scanned again with no acknowledgements, so it must be clean.

**Result:** one distinct value, found 4 times. It is the embedded RSA private key `HuAuth.PRIVATE_KEY` (848 characters, fingerprint `54979e94c99b`), in the source and in the engine classes of the engine JAR and the full AAR. Its provenance and authorization are unresolved (QA-08 BLOCKED). It therefore **blocks publication of the engine JAR and the full AAR**, as the status page already says ("No full-engine publication"). The adapter AAR, the only published artifact, has no finding.

False positives handled: SHA-256 and git ids (the project's own pins), JVM class names in class files, and a character table (`ContentCrypto`'s alphabet).

## 2. Forbidden API audit

The library sources (`CarLife-Phone-Lib/src/main`, `sdk/src`) contain no:

* command execution;
* Java deserialization (`ObjectInputStream`);
* custom TLS trust (`TrustManager`, `HostnameVerifier`);
* `setAccessible`;
* native loading;
* cleartext `http://` URL.

No log call prints key material, PINs or tokens.

Protocol-mandated cryptography is reported, not changed. The CarLife V2 protocol requires:

* 3 ECB transformations (`RSA/ECB/PKCS1Padding` for the key exchange and authentication, `AES/ECB/PKCS5Padding` for content);
* 1 MD5 digest (the V2 authentication digest).

Random values come from `SecureRandom` only. These are weaknesses of the protocol, which a head unit dictates; changing them would break compatibility.

## 3. Dependencies, SBOM and advisories

`tests/qa36_deps.py` writes a CycloneDX 1.5 SBOM of 43 components:

* **Runtime:** 1, `kotlin-stdlib`, supplied by the app; the AAR declares no dependency.
* **Build and test tools:** 42, each pinned by SHA-256. They are the Kotlin compiler, R8, android-all, JUnit, Hamcrest and the 37-entry Robolectric lock.

It then queries [OSV](https://osv.dev) for every component. It fails on an advisory for a runtime component, and prints advisories for build and test tools for review (they do not ship).

**CI result ([run 50315172013](https://github.com/hp8crn9vmd-code/carlifepro/actions/runs/50315172013)):** no advisory for the runtime component. Two test-only tools from the Robolectric lock have advisories:

* `org.bouncycastle:bcprov-jdk18on:1.78.1`: GHSA-574f-3g2m-x479, GHSA-9pwp-9qqc-pr26, GHSA-c3fc-8qff-9hwx, GHSA-p93r-85wp-75v3 and GHSA-qp49-qgx5-5m26;
* `com.google.guava:guava:33.3.1-jre`: GHSA-xxph-c9ww-hj94.

They run only inside the Robolectric tests and are not in any AAR. Upgrading them means a new Robolectric lock, which is a change to the pinned SDK tree, left for review.

## 4. Input limits and trust boundary

Covered by earlier evidence, not repeated here:

* QA-06: 100,000 fuzzed frames, no crash and bounded parsing.
* QA-25: garbage, malformed messages, stalls and exhaustion.
* QA-08: trust boundary. It remains BLOCKED on the credential.

## Limitations

* Pattern and entropy based. A low-entropy or split secret can be missed.
* Git history is not scanned, only the current tree and the built artifacts.
* The advisory lookup depends on OSV and runs in CI. This session's network does not reach OSV, so there was no local run.
