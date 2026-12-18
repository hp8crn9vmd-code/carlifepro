# Integrate CarLifePro into an Android app

A short checklist that takes an app from nothing to a running projection. The [SDK guide](../sdk/README.md) has the full contract for every call; this page is the order to do them in.

## 1. Add the library

```sh
./project build out/carlifepro      # or download the verified-sdk-artifacts of a manual CI run
```

Copy the AAR into `app/libs/` and declare it with the Kotlin standard library. Use compile SDK 35, min SDK 29 and JVM target 17.

```kotlin
dependencies {
    implementation(files("libs/carlifepro.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
}
```

## 2. Declare what the host app needs

The AAR only declares the optional `android.hardware.usb.accessory` feature. The host app adds what its routes use:

| Need | Manifest entries |
| --- | --- |
| Screen capture | A foreground `service` with `android:foregroundServiceType="mediaProjection"`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` (API 34+) |
| Playback audio capture | `RECORD_AUDIO` (runtime grant before `playback = true`) |
| Wireless and debug routes | `INTERNET` |
| USB accessory attach | An activity `intent-filter` for `android.hardware.usb.action.USB_ACCESSORY_ATTACHED` that calls `discovery.refreshUsb()` |

## 3. Discover, ask, connect

```kotlin
val routes = Routes(SessionConfig(deviceInfo = identity))

val discovery = AutoDiscovery(context, object : DiscoveryListener {
    override fun onUsb(accessory: UsbAccessory, permitted: Boolean) { offer(accessory, permitted) }
    override fun onWireless(target: WirelessTarget) { offer(target) }
}).start(wireless = true)

// after the user picked a head unit and Android granted access
val endpoint = routes.usb(usbManager, accessory)
val session = ScreenCapture(projection, densityDpi, playback = true)
    .start(endpoint, listener, retries = 2)
```

Use `ProjectionSession(endpoint, listener).start()` instead of `ScreenCapture` when the app owns its encoder. In that case pass the encoder's codec-config buffer to `output.configure(...)` every time the encoder emits one: since this release a changed SPS/PPS is resent in front of the next key frame automatically, so a reconfigured encoder (new size or profile) no longer needs a pause and restart.

On a slow link the session lowers the video bitrate and raises it again later (bandwidth-adaptive bitrate). `ScreenCapture` follows it on its own. An app that owns its encoder reads `output.targetBitrate` and applies it with `MediaCodec.setParameters` and `PARAMETER_KEY_VIDEO_BITRATE`, without restarting the encoder. Set `SessionConfig.adaptiveBitrate = false` to keep the negotiated bitrate.

## 4. React to events

* `onEvent` reports `CONNECTING → NEGOTIATING → CONNECTED → PLAYING`, `PAUSED`, `RETRYING` and finally `CLOSED` with a `Reason`. Only `LOST` and `TIMEOUT` are retried. `retries` bounds one outage: a link that played again gets the full budget and the 250 ms first backoff for the next drop, so a long drive survives any number of short drops.
* When the head unit pauses, starts or resets the video, the session drops video still queued for the old picture and asks for a key frame; answer `onKeyFrameRequest` promptly (for example `PARAMETER_KEY_REQUEST_SYNC_FRAME`). A custom `Transport` should implement `dropQueuedVideo()` to get the same.
* `onTouch` delivers head-unit touches; map them with `touch.fit(contentWidth, contentHeight)`. A finger still down when the head unit pauses the video or the session ends gets a CANCEL first, so an injected gesture never stays pressed.
* Callbacks run on I/O threads. Return quickly and post UI work to the main thread.

## 5. Tear down

```kotlin
discovery.close()
session.close()            // idempotent
session.diagnostics()      // phases, timings, frame and drop counters for support logs
```

## Verify an integration

Run `./project verify` before shipping a modified library and `bash tests/qa15-video.sh` after any change to the video path. Physical head units, OEM authentication and vehicle displays still need a bench test; see [verification status](VERIFICATION-STATUS.md).
