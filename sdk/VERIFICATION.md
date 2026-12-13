# Android SDK verification

Baseline 5d4771fe8bada282811923c26fdabe65f769bbb1. All additions live in sdk/. The packaging check extracts the original library JAR from the AAR and compares every byte with the build input.

## 2026-12-13 software run

* JDK 21, Kotlin CLI 2.1.20 targeting JVM 17, Android 35 revision 2 and D8 8.7.18 with minimum API 29. These results cover the standalone CLI build. The existing Gradle build was not used.
* Original suite 152/152 JVM and 44/44 Python head unit tests passed.
* SDK 13/13 passed, including 3 Android 15 Robolectric tests, 200 concurrent cancellation iterations, 20 rejection-and-EOF trials, permission denial, setup timeouts, retry, touch mapping and bounded diagnostic history.
* The repository's Python head unit returned AUTH OK and received H.264 frames and PCM over both debug relay modes and six native TCP sockets on loopback. The SDK received touch in each run. Sessions used synthetic media.
* D8 converted the packaged classes, engine and Kotlin runtime to release dex. No app was installed.

No Android system emulator, physical USB accessory, Wi-Fi hardware, ADB link, hardware codec, real playback capture or production vehicle was exercised.
