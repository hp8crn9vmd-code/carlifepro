package demo.consumer

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import carlife.phone.protocol.DeviceInfo
import carlife.phone.sdk.*
import carlife.phone.session.SessionConfig

/** Exercises the public SDK surface the integration guide names; QA-34 runs it on an emulator. */
class MainActivity : Activity() {
    private var discovery: AutoDiscovery? = null
    private var session: ProjectionSession? = null
    val routes by lazy { Routes(SessionConfig(DeviceInfo(brand = "demo", model = "consumer"))) }

    val listener = object : Listener {
        override fun onEvent(event: Event) { Log.i(TAG, "event ${event.phase} attempt ${event.attempt} ${event.reason ?: ""}") }
        override fun onStream(output: Output) {
            Log.i(TAG, "stream ${output.format} bitrate ${output.targetBitrate}")
        }
        override fun onKeyFrameRequest() { Log.i(TAG, "key frame requested") }
        override fun onTouch(touch: Touch) { Log.i(TAG, "touch ${touch.fit(1280, 720)}") }
        override fun onKey(code: Int, action: Int?, modifiers: Int) { Log.i(TAG, "key $code") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discovery = AutoDiscovery(this, object : DiscoveryListener {
            override fun onUsb(accessory: UsbAccessory, permitted: Boolean) {
                if (permitted) connect(routes.usb(getSystemService(UsbManager::class.java), accessory))
            }
            override fun onWireless(target: WirelessTarget) { connect(routes.wireless(target) { true }) }
            override fun onUnavailable(mode: Mode) { Log.i(TAG, "unavailable $mode") }
        }).start(wireless = true)
        // A debug route the emulator test drives through adb reverse (QA-34).
        intent.getIntExtra("debugPort", 0).takeIf { it > 0 }?.let { connect(routes.debug(Mode.USB_DEBUGGING, it)) }
        Log.i(TAG, "ready")
    }

    fun connect(endpoint: Endpoint) {
        if (session != null) return
        session = ProjectionSession(endpoint, listener, retries = 2).start()
    }

    fun capture(projection: MediaProjection, endpoint: Endpoint) =
        ScreenCapture(projection, resources.displayMetrics.densityDpi, playback = false).start(endpoint, listener)

    override fun onDestroy() {
        session?.close()
        session?.diagnostics()?.let { Log.i(TAG, "diagnostics $it") }
        discovery?.close()
        super.onDestroy()
    }

    companion object { const val TAG = "QA32" }
}

class ProjectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
