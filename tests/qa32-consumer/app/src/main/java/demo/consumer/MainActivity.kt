package demo.consumer

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import carlife.phone.protocol.DeviceInfo
import carlife.phone.sdk.*
import carlife.phone.session.SessionConfig

/** Exercises the public SDK surface the integration guide names; QA-34 runs it on an emulator. */
class MainActivity : Activity() {
    private var discovery: AutoDiscovery? = null
    private var session: ProjectionSession? = null
    private var testMode = false
    private var capturePort = 0
    val routes by lazy { Routes(SessionConfig(DeviceInfo(brand = "demo", model = "consumer"))) }

    val listener = object : Listener {
        override fun onEvent(event: Event) { Log.i(TAG, "event ${event.phase} attempt ${event.attempt} ${event.reason ?: ""}") }
        override fun onStream(output: Output) {
            Log.i(TAG, "stream ${output.format} bitrate ${output.targetBitrate}")
            if (testMode) produce(output)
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
        intent.getIntExtra("debugPort", 0).takeIf { it > 0 }?.let { testMode = true; connect(routes.debug(Mode.USB_DEBUGGING, it)) }
        // QA-35: real screen capture after the user's consent, sent to a head unit on the debug route.
        capturePort = intent.getIntExtra("capturePort", 0)
        if (capturePort > 0 && savedInstanceState == null) {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val ask = if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else manager.createScreenCaptureIntent()
            Log.i(TAG, "consent requested")
            startActivityForResult(ask, CONSENT)
        }
        Log.i(TAG, "ready")
    }

    fun connect(endpoint: Endpoint) {
        if (session != null) return
        session = ProjectionSession(endpoint, listener, retries = 2).start()
    }

    /** QA-34 test mode: synthetic 30 fps video and 10 ms PCM to the current output until it ends (no encoder). */
    private fun produce(output: Output) = Thread({
        val csd = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        fun frame(key: Boolean) = ByteArray(if (key) 12_000 else 3_000).also { it[3] = 1; it[4] = if (key) 0x65 else 0x41; it[5] = 0x88.toByte() }
        output.configure(csd)
        var n = 0L
        var sent = 0
        val start = System.nanoTime()
        while (output.active) {
            val pts = (System.nanoTime() - start) / 1000
            if (n % 3 == 0L && output.video(frame(n % 90 == 0L), pts, n % 90 == 0L)) sent++
            if (output.format.audio == Audio.PCM16_LE) output.audio(ByteArray(output.format.sampleRate / 100 * 4), pts)
            if (n % 300 == 0L) Log.i(TAG, "produced $sent frames")
            n++
            Thread.sleep(10)
        }
        Log.i(TAG, "output ended after $sent frames")
    }, "qa34-producer").start()

    fun capture(projection: MediaProjection, endpoint: Endpoint) =
        ScreenCapture(projection, resources.displayMetrics.densityDpi, playback = false).start(endpoint, listener)

    @Deprecated("platform API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CONSENT) return
        if (resultCode != RESULT_OK || data == null) { Log.i(TAG, "consent denied: nothing captured"); return }
        Log.i(TAG, "consent granted")
        animate()
        startForegroundService(Intent(this, ProjectionService::class.java)
            .putExtra("port", capturePort).putExtra("code", resultCode).putExtra("data", data))
    }

    /**
     * QA-35: a virtual display only renders when the screen changes, so a still screen yields almost no encoder
     * frames. A counter redrawn every 33 ms gives the real encoder a steady 30 fps of content to capture.
     */
    private fun animate() {
        val view = android.widget.TextView(this).apply { textSize = 64f; gravity = android.view.Gravity.CENTER }
        setContentView(view)
        var n = 0
        val tick = object : Runnable {
            override fun run() {
                if (isDestroyed) return
                n++
                view.text = "frame $n"
                view.setBackgroundColor(android.graphics.Color.rgb(n * 7 % 256, n * 13 % 256, n * 29 % 256))
                view.postDelayed(this, 33)
            }
        }
        view.post(tick)
    }

    override fun onDestroy() {
        session?.close()
        session?.diagnostics()?.let { Log.i(TAG, "diagnostics $it") }
        discovery?.close()
        super.onDestroy()
    }

    companion object { const val TAG = "QA32"; const val CONSENT = 35 }
}
