# CarLifePro Android SDK

This phone-side adapter targets API 29 and later. It includes the independent Kotlin/JVM CarLife engine and a Kotlin API in `carlife.phone.sdk`. No other projection app or SDK is needed. See [test evidence](VERIFICATION.md). This checkout has no explicit distribution license for the original library. Verify your rights before redistribution. The adapter does not grant new rights to existing code.

## Build and consume

Use Linux, Bash, curl, unzip, Python 3.10+, JDK 21 and Kotlin CLI 2.1.20 with local sockets enabled for tests. The build compiles the original source directly for JVM 17 and runs its JUnit suite. It checks the official Android 35 revision 2 platform hash. The existing Gradle files are untouched. The receiver tests need FFmpeg with libx264. The separate Python test suite needs pytest.

```sh
./sdk/build.sh
./sdk/test.sh
(cd CarLife-Phone-Lib/tools/headunit-emulator && python3 -m pytest -q -p no:cacheprovider)
```

Copy `sdk/build/carlifepro.aar` into the app's libs directory. Use compile SDK 35, min SDK 29, Java/Kotlin target 17 and a Kotlin 2.1.20 compatible toolchain.

```kotlin
dependencies {
    implementation(files("libs/carlifepro.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
}
```

The local archive already includes the original engine JAR. Remove separate copies from the app. Existing CarLifeSession, SessionConfig, SessionListener and transport APIs remain accessible.

## Create approved routes

```kotlin
import carlife.phone.protocol.DeviceInfo
import carlife.phone.session.SessionConfig
import carlife.phone.sdk.Routes

fun routes(identity: DeviceInfo) = Routes(SessionConfig(deviceInfo = identity))
```

Use the app's authorized, stable device properties. SessionConfig retains the original authentication, encryption and video sizing defaults. A received negative authentication result terminates the projection. CONNECTED means the greeting has been processed. It does not guarantee negotiated encryption. Some receivers omit authentication or encryption. Never use discovery as proof of identity.

* `routes.usb(manager, accessory)` opens the selected Baidu / CarLife accessory using the existing outer-header stream transport. This identity comes from `tools/headunit-emulator/usb_headunit.py`. The adapter rechecks permission and never falls back to a radio.
* The phone advertises and the head unit initiates a connection. AutoDiscovery reports eligible IPv4 LAN interfaces for selection, not nearby vehicle identities. Use `routes.wireless(target) { peer -> peer == approvedAddress }`. Only choose a trusted LAN. The built-in beacon advertises on the selected interface without address sweeps. Its legacy UDP probe responder listens on port 8999. The six channel listeners bind to the selected IPv4 address and require the same approved peer. The filter runs on the accept thread and must return promptly. With addresses already known, `routes.wireless(local, peer)` skips advertisement and waits for that exact address. Wi-Fi association and hotspot consent are owned by the host. Use INTERNET for sockets.
* Both debug modes require a local forwarding endpoint to a CarLife outer-header stream receiver. The included Python head unit supports this format. Native wireless TCP6 has different framing.
* Setup timeout applies separately to channel assembly, greeting and the first video start. The default is 30 seconds per stage. The adapter follows the legacy resolution policy, receiver rate changes, bitrate ceilings, stall and pause signals. The media channel uses stereo PCM16 at the profile rate, default 48 kHz. The existing engine supplies wire timestamps.

## Session lifecycle

Both SDKs expose this API under their own namespace. Import the selected SDK's classes. Resolve same-name imports with Kotlin aliases when using both libraries.

```kotlin
val discovery = AutoDiscovery(context, object : DiscoveryListener {
    override fun onUsb(accessory: UsbAccessory, permitted: Boolean) {
        // Present this candidate. Ask Android for permission if needed.
    }
    override fun onWireless(target: WirelessTarget) {
        // Present the candidate to the user before selecting a route.
    }
}).start(wireless = true)

// After permission and selection
val endpoint = routes.usb(manager, accessory)
val listener = object : Listener {
    override fun onEvent(event: Event) { /* post a status update */ }
    override fun onTouch(touch: Touch) {
        val mapped = touch.fit(contentWidth, contentHeight) ?: return
        // Deliver the points to the consenting app's own UI.
    }
}
val session = ScreenCapture(projection, densityDpi, playback = true)
    .start(endpoint, listener, retries = 2)

// During teardown
discovery.close()
session.close()
```

* Call discovery on the main thread. It enumerates attached accessories and watches for changes. Forward an Activity's accessory attach intent or an Android USB permission result by calling `refreshUsb()`. Use `start(wireless = false)` for USB-only discovery. Wireless search is bounded to about 15 seconds. Create a new discovery instance for another search.
* The host obtains Android permission for the chosen accessory and uses a fresh MediaProjection consent token. Run a compliant foreground service of type mediaProjection. Declare FOREGROUND_SERVICE and, on applicable releases, FOREGROUND_SERVICE_MEDIA_PROJECTION. Obtain RECORD_AUDIO before enabling playback capture. Only eligible media/game playback is captured. Protected content and other apps' capture policies still apply.
* A ScreenCapture consumes one projection, registers for revocation, and reuses one virtual display across format changes and retries. It uses a surface AVC encoder, responds to sync-frame requests and follows the negotiated video parameters. Treat capture termination as final. A later capture needs fresh consent.
* For an app-owned encoder, start `ProjectionSession(endpoint, listener, retries = 2).start()` instead. Feed the current Output received by onStream from a producer thread. Follow output.format, send Annex B SPS/PPS via configure, then key and delta access units via video. Use monotonic presentation times in microseconds. For audio send stereo signed little-endian PCM16 at the specified rate or AAC-LC framed as ADTS only when negotiated. Skip audio for NONE. Do not feed the output yourself when ScreenCapture is producing media. A false return indicates rejection or a stale stream. Stop using old outputs on pause, format change or reconnection.
* Callbacks can arrive on different I/O threads. Return promptly. Post UI work to the main thread. Keep media writes and `awaitClosed(timeoutMs)` off the main thread and out of callbacks. Touch.fit assumes centered aspect-fit rendering and discards events outside the video content. A host with a custom crop or rotation must use its own transform. The SDK forwards input events only. It performs no global input injection.
* Retry applies only to loss and timeouts. Each attempt opens fresh resources and uses capped exponential delays from 250 ms to 8 s. Permission denial, rejected authentication, explicit disconnect and invalid input terminate the session. A reattached accessory may require a new grant and session. close is idempotent. Diagnostics retain up to 64 phase events, monotonic elapsed times, attempt numbers, end reasons and counters. Media counts describe accepted SDK calls, not delivery acknowledgments. Raw packets, PINs, peer identifiers and exception messages are absent.
* For USB Debugging or Wireless Debugging, select `routes.debug(Mode.USB_DEBUGGING, localPort)` or `routes.debug(Mode.WIRELESS_DEBUGGING, localPort)`. Before starting, have an authorized host set up an Android reverse forward to the compatible receiver and confirm the selected ADB transport. Both modes connect only to 127.0.0.1 on that port. The mode records host intent. The SDK cannot identify which physical link backs the forward. It never enables debugging, pairs an ADB host, handles ADB credentials or discovers network debugging ports. Remove the forward after use.

## Remaining validation

Use a controlled test bench with an approved phone and receiver. Verify Android permission denial, revocation, unplug under load, accessory re-enumeration, USB framing boundaries, both ADB transport types, native wireless setup and recovery after radio loss. Check OEM authentication and encryption with authorized provisioning. Verify orientation changes, display scaling, hardware encoder profiles, actual captured audio and A/V sync, multitouch alignment, long-running thermal behavior, battery use, latency and memory. Complete app-level release tests with the consuming app's Gradle, shrinking and permission configuration before making compatibility claims.
