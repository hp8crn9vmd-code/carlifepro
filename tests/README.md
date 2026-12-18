# CarLifePro test map

| Group | Original inputs and checks |
| --- | --- |
| Unit | [JVM tests](../CarLife-Phone-Lib/src/test/kotlin) through the [test-only JUnit filter](LegacySuite.kt). |
| Integration | [Packaged SDK tests](../sdk/test), D8, Android simulation, loopback USB framing, debugging tunnels, TCP6, recovery, media and touch. |
| Video integrity | [QA-15](../docs/QA-15-VIDEO-INTEGRITY.md): real libx264 streams through the session and a loopback transport, byte-exact and frame-exact (`bash tests/qa15-video.sh`). |
| Frame pacing | [QA-16](../docs/QA-16-FRAME-PACING.md): FPS, jitter, latency, slow and stopped head unit, key frame recovery (`bash tests/qa16-pacing.sh`). |
| Bitrate control | [QA-17](../docs/QA-17-BITRATE-CONTROL.md): negotiated bitrate matrix, key-frame ceilings, delivered bitrate, constrained link without and with adaptive bitrate (`bash tests/qa17-bitrate.sh`). |
| Audio integrity | [QA-18](../docs/QA-18-AUDIO-INTEGRITY.md): byte-exact PCM at every sample rate, packet limits, encryption, back-pressure, pause/resume (`bash tests/qa18-audio.sh`). |
| A/V synchronization | [QA-19](../docs/QA-19-AV-SYNC.md): arrival skew of timed flashes and ticks, steady, slow link, pause/resume, reconnect, wireless (`bash tests/qa19-avsync.sh`). |
| Touch accuracy | [QA-20](../docs/QA-20-TOUCH-ACCURACY.md): both touch modes through the engine, SDK aspect-fit mapping against an exact oracle (`bash tests/qa20-touch.sh`). |
| Multi-touch and keys | [QA-21](../docs/QA-21-MULTI-TOUCH.md): ordering, gesture transitions, interrupted gestures, hard keys (`bash tests/qa21-multitouch.sh`). |
| OEM events | [QA-22](../docs/QA-22-OEM-EVENTS.md): pause and stop, resume paths, seeded soak, backlog at pause, congestion recovery (`bash tests/qa22-oem-events.sh`). |
| Session recovery | [QA-23](../docs/QA-23-SESSION-RECOVERY.md): 1,000 seeded reconnect cycles on all routes, terminal results never retried, no stale outputs (`bash tests/qa23-recovery.sh`). |
| Concurrency | [QA-24](../docs/QA-24-CONCURRENCY.md): 1,000 seeded close races in startup, opening, negotiation, authentication, media and backoff (`bash tests/qa24-concurrency.sh`). |
| Fault injection | [QA-25](../docs/QA-25-FAULT-INJECTION.md): ten fault classes through a byte-level proxy and the SDK route (`bash tests/qa25-faults.sh`). |
| Memory leak | [QA-26](../docs/QA-26-MEMORY-LEAK.md): heap after GC over 400 projection cycles and a 36,000-frame session against declared budgets (`bash tests/qa26-memory.sh`). |
| Resource leak | [QA-27](../docs/QA-27-RESOURCE-LEAK.md): library threads, sockets and file descriptors over 150 sessions on three routes (`bash tests/qa27-resources.sh`). |
| Latency benchmark | [QA-28](../docs/QA-28-LATENCY.md): connect, handshake, first frame, frame, touch and reconnect on the loopback SDK route, two runs compared (`bash tests/qa28-latency.sh`). |
| Throughput benchmark | [QA-29](../docs/QA-29-THROUGHPUT.md): in-memory and loopback video and audio bytes/s, frames/s, CPU and RSS against a raw reference socket, two runs compared (`bash tests/qa29-throughput.sh`). |
| Short stress | [QA-30](../docs/QA-30-SHORT-STRESS.md): three lanes of video, audio and touches for 5 minutes with a seeded fault every 1-3 s; every fault recovers, heap flat, threads and fds back to baseline (`bash tests/qa30-stress.sh`). |
| Combined SDK | [QA-31](../docs/QA-31-COMBINED-SDK.md): CarLifePro with CarLinkPro (read-only, pinned commit): no duplicate class or resource, disjoint route selection, concurrent sessions isolated, one app with both SDKs (`bash tests/qa31-combined.sh`, needs `ANDROID_HOME`). |
| Android APK build | [QA-32](../docs/QA-32-APK-BUILD.md): a consumer app built with pinned AGP/Gradle against the full and the adapter-only SDK, debug, release and minified; manifests, dex, signatures and dependencies checked (`bash tests/qa32-apk.sh`, needs `ANDROID_HOME`). |
| R8 compatibility | [QA-33](../docs/QA-33-R8.md): the SDK shrunk, optimized and obfuscated by R8 without keep rules behaves like the plain SDK (`bash tests/qa33-r8.sh`). |
| Android emulator | [QA-34](../docs/QA-34-ANDROID-EMULATOR.md): the consumer app on emulators at API 29 and 35, driven from a host head unit through launch, touches, link loss, background, rotation and force stop (`emulator` CI job, `bash tests/qa34-emulator.sh`). |
| Permissions | [QA-35](../docs/QA-35-PERMISSIONS.md): MediaProjection consent denied and granted on the emulators (foreground service, real encoder), stop during capture; USB permission and revocation by Robolectric (same `emulator` job). |
| Security audit | [QA-36](../docs/QA-36-SECURITY-AUDIT.md): redacted secret scan of sources and artifacts, adapter AAR free of credentials, forbidden API audit, SBOM and OSV advisories (`bash tests/qa36-security.sh`). |
| API compatibility | [QA-37](../docs/QA-37-API-COMPATIBILITY.md): public JVM signatures of the SDK against the released AAR and of the engine against `dd7c6a7`, enum constants, AAR layout and manifest, earlier SDK tests on the current SDK (`bash tests/qa37-api.sh`, needs `GH_TOKEN`). |
| Release validation | [QA-38](../docs/QA-38-RELEASE-VALIDATION.md): stage the adapter-only AAR as a release candidate with NOTICE, licenses, integration guide, SHA256SUMS and provenance; two clean builds identical; checksums, provenance and AAR contents verified; secret scan; clean consumer install; Markdown links and documented Kotlin compiled; publishes nothing (`bash tests/qa38-release.sh`, needs `ANDROID_HOME`) |
| Extended | [Python head-unit tests](../CarLife-Phone-Lib/tools/headunit-emulator/tests). Use Python 3.10+ with pytest, verified with 8.4.2. |
| Layout | Run `bash tests/guards.sh` to check refusals in a disposable Git index. |

## Credential boundary

The pinned baseline includes a credential whose authorization is unverified. The original legacy script runs two tests that exercise it. The wrapper compiles the same engine with the original JVM target and module name. Its separate JUnit launcher excludes exactly `SecurityTest.authSignatureDecryptsWithPublicKey` and `CarLifeSessionTest.authenticationVariants` and requires the other 156 tests to pass. The original scripts and test methods remain intact. The [prior isolated fixture run](../sdk/reports/VERIFICATION-34744ac.md) describes the two simulated cases. They are not counted as passes by the wrapper.

## Artifacts

The full engine JAR and combined SDK AAR are built for local digest and compatibility checks only in a disposable directory. They are never staged by the wrapper. The original packager also produces the released `carlifepro-adapter.aar` from the same SDK classes without the engine. Its digest must match the published adapter. Use a separately authorized engine JAR, Kotlin stdlib and the [adapter-only instructions](../sdk/00-START-HERE.md). Staging includes those instructions, NOTICE, licenses and reports.

See [the SDK verification record](../sdk/VERIFICATION.md). Software emulators and synthetic challenges do not validate physical links, OEM credentials or vehicle interoperability.
