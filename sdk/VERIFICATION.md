# Android SDK verification

Baseline 5d4771fe8bada282811923c26fdabe65f769bbb1. All additions live in sdk/. The packaging check extracts the original library JAR from the AAR and compares every byte with the build input.

## 2026-12-13 software run

* JDK 21, Kotlin CLI 2.1.20 targeting JVM 17, Android 35 revision 2 and D8 8.7.18 with minimum API 29. These results cover the standalone CLI build. The existing Gradle build was not used.
* Original suite 152/152 JVM and 44/44 Python head unit tests passed.
* SDK 16/16 passed, including 4 Android 15 Robolectric tests, 200 concurrent cancellation iterations, 20 rejection-and-EOF trials, permission denial, setup timeouts, retry, touch mapping and bounded diagnostic history.
* The repository's Python head unit returned AUTH OK and received H.264 frames and PCM over the USB stream transport on a simulated duplex, both debug relay modes and six native TCP sockets on loopback. The six-socket run discovered the phone by UDP beacon and used the peer approval filter. The SDK received touch in each run. The generated 1280×720 baseline AVC keyframe was repeated alongside synthetic PCM. FFmpeg decoded the first received frame to the same SHA-256 as the source in all four modes. This does not measure audio quality or A/V sync.
* D8 converted the packaged classes, engine and Kotlin runtime to release dex. No app was installed.
* Additional socket tests covered post-greeting silence followed by successful reconnect, an explicit exit with no retry, and 1920×720 at 30 fps changing to 20 fps with pause and resume. Old output handles became inactive.
* Android simulation with scripted codec buffers verified offset handling, reuse of one virtual display across resolution changes and release after consent revocation.
* A separate optional cross-SDK consumer test compiled the two archives and their original APIs together, ran a class loading and endpoint smoke test, checked for duplicate entries and passed D8. No Android Gradle Plugin build or R8 shrinking was run.
* Two builds using the same original JAR produced identical AAR SHA-256 `d5756e81149cc5d88ab6a08a169ed035951007fc366df30bca24e4df9120e6b3`.

No Android system emulator, physical USB accessory, Wi-Fi hardware, ADB link, hardware codec, real playback capture or production vehicle was exercised.
