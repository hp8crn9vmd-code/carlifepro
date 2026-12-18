package carlife.phone.sdk

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.MediaFormat
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaCodecInfo
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import android.media.projection.MediaProjection
import android.os.Handler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow

@Implements(UsbManager::class)
class UsbState {
    var items: Array<UsbAccessory>? = null
    var granted = false
    @Implementation fun getAccessoryList() = items
    @Implementation fun hasPermission(item: UsbAccessory) = granted && items?.contains(item) == true
}

@Implements(MediaProjection::class)
class Consent {
    var current: MediaProjection.Callback? = null
    val stopped = CountDownLatch(1)
    var displays = 0
    var screen: VirtualDisplay? = null
    @Implementation fun createVirtualDisplay(name: String, width: Int, height: Int, densityDpi: Int,
                                             flags: Int, surface: Surface?, callback: VirtualDisplay.Callback?,
                                             handler: Handler?): VirtualDisplay {
        check(current != null && surface != null && width == 1280 && height == 720)
        check(++displays == 1)
        return Shadow.newInstanceOf(VirtualDisplay::class.java).also { screen = it }
    }
    @Implementation fun registerCallback(value: MediaProjection.Callback, handler: Handler?) {
        check(current == null && handler != null)
        current = value
    }
    @Implementation fun unregisterCallback(value: MediaProjection.Callback) {
        check(current === value)
        current = null
    }
    @Implementation fun stop() { stopped.countDown() }
}

@Implements(VirtualDisplay::class)
class DisplayState {
    val sizes = mutableListOf<Pair<Int, Int>>()
    var released = false
    @Implementation fun setSurface(value: Surface?) {}
    @Implementation fun resize(width: Int, height: Int, densityDpi: Int) { sizes += width to height }
    @Implementation fun release() { released = true }
}

/** Script two output buffers per encoder. No hardware encoding or screen capture. */
@Implements(MediaCodec::class)
class EncoderState {
    companion object {
        @JvmStatic @Implementation fun createEncoderByType(type: String): MediaCodec {
            check(type == MediaFormat.MIMETYPE_VIDEO_AVC)
            return Shadow.newInstanceOf(MediaCodec::class.java)
        }
    }
    var step = 0
    /** Like an encoder that refuses any requested profile; [formats] records each configure call. */
    var refuseProfile = false
    val formats = mutableListOf<MediaFormat>()
    @Implementation fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        check(flags == MediaCodec.CONFIGURE_FLAG_ENCODE)
        formats += format
        if (refuseProfile && format.containsKey(MediaFormat.KEY_PROFILE)) throw IllegalStateException("configure failed")
    }
    @Implementation fun reset() {}
    @Implementation fun createInputSurface() = Surface()
    @Implementation fun start() {}
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (step > 1) {
            Thread.sleep(3)
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }
        val flags = if (step == 0) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else MediaCodec.BUFFER_FLAG_KEY_FRAME
        info.set(1, 5, 1234L, flags)
        return step++
    }
    @Implementation fun getOutputBuffer(index: Int): ByteBuffer =
        ByteBuffer.wrap(byteArrayOf(44, 0, 0, 0, 1, if (index == 0) 0x67 else 0x65, 44))
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) {}
    @Implementation fun release() {}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [UsbState::class, Consent::class])
class AndroidTest {
    @Test fun usbSelectionAttachPermissionAndDetach() {
        val app = RuntimeEnvironment.getApplication()
        val usb = app.getSystemService(UsbManager::class.java)!!
        val shadow = Shadow.extract<UsbState>(usb)
        val item = accessory(true)
        val wrong = accessory(false)
        shadow.items = arrayOf(wrong, item)
        val changes = mutableListOf<String>()
        val discovery = AutoDiscovery(app, object : DiscoveryListener {
            override fun onUsb(accessory: UsbAccessory, permitted: Boolean) {
                assertEquals(item, accessory)
                changes.add(permitted.toString())
            }
            override fun onDetached(accessory: UsbAccessory) { changes.add("removed") }
            override fun onWireless(target: WirelessTarget) = fail()
        }).start(wireless = false)
        discovery.refreshUsb()
        assertThrows(IllegalArgumentException::class.java) { routes().usb(usb, wrong) }
        val session = ProjectionSession(routes().usb(usb, item), object : Listener {}).start()
        assertTrue(session.awaitClosed(3000))
        assertEquals(Reason.DENIED, session.state.reason)
        assertEquals(1, session.state.attempt)
        shadow.granted = true
        discovery.refreshUsb()
        shadow.items = null
        discovery.refreshUsb()
        assertEquals(listOf("false", "true", "removed"), changes)
        discovery.close()
        discovery.close()
    }

    @Test fun consentRevocationClosesPendingSession() {
        val projection = Shadow.newInstanceOf(MediaProjection::class.java)
        val consent = Shadow.extract<Consent>(projection)
        val endpoint = Endpoint(Mode.USB_ONLY) {
            val latch = CountDownLatch(1)
            it.own { latch.countDown() }
            latch.await()
            Reason.LOST
        }
        val capture = ScreenCapture(projection, 320)
        val session = capture.start(endpoint, object : Listener {})
        consent.current!!.onStop()
        assertTrue(session.awaitClosed(2000))
        assertEquals(Reason.CANCELLED, session.state.reason)
        assertTrue(consent.stopped.await(2, TimeUnit.SECONDS))
        assertNull(consent.current)
        assertThrows(IllegalStateException::class.java) { capture.start(endpoint, object : Listener {}) }
    }

    @Test @Config(shadows = [Consent::class, DisplayState::class, EncoderState::class])
    fun captureReusesDisplayAndReleasesItWhenRevoked() {
        val projection = Shadow.newInstanceOf(MediaProjection::class.java)
        val consent = Shadow.extract<Consent>(projection)
        val received = LinkedBlockingQueue<Int>()
        val advance = CountDownLatch(1)
        val endpoint = Endpoint(Mode.USB_ONLY) { run ->
            val done = CountDownLatch(1)
            run.own { done.countDown(); advance.countDown() }
            for (width in listOf(1280, 1920)) {
                val format = Format(width, width * 9 / 16, 30, 2400000, Avc.BASELINE, Audio.NONE, 0)
                var configured = false
                run.publish(Output(format, run, { bytes ->
                    configured = bytes.contentEquals(byteArrayOf(0, 0, 0, 1, 0x67))
                }, { data, time, key ->
                    check(configured && time == 1234L && key && data.contentEquals(byteArrayOf(0, 0, 0, 1, 0x65)))
                    received.offer(width)
                }, { _, _ -> false }))
                if (width == 1280) advance.await()
            }
            done.await()
            Reason.LOST
        }
        ScreenCapture(projection, 320).start(endpoint, object : Listener {}).use { session ->
            assertEquals(1280, received.poll(4, TimeUnit.SECONDS))
            advance.countDown()
            assertEquals(1920, received.poll(4, TimeUnit.SECONDS))
            consent.current!!.onStop()
            assertTrue(session.awaitClosed(2000))
            assertTrue(consent.stopped.await(2, TimeUnit.SECONDS))
            assertEquals(1, consent.displays)
            val display = Shadow.extract<DisplayState>(consent.screen!!)
            assertEquals(listOf(1920 to 1080), display.sizes)
            assertTrue(display.released)
        }
    }

    @Test fun negotiatedFormatReachesCodec() {
        val format = encoderFormat(Format(1920, 720, 25, 3200000, Avc.BASELINE, Audio.PCM16_LE, 48000))
        assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH))
        assertEquals(720, format.getInteger(MediaFormat.KEY_HEIGHT))
        assertEquals(25, format.getInteger(MediaFormat.KEY_FRAME_RATE))
        assertEquals(3200000, format.getInteger(MediaFormat.KEY_BIT_RATE))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, format.getInteger(MediaFormat.KEY_PROFILE))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, format.getInteger(MediaFormat.KEY_LEVEL))
    }

    @Test fun avcLevelFitsTheNegotiatedFormat() {
        fun level(w: Int, h: Int, fps: Int, bitrate: Int) = avcLevel(Format(w, h, fps, bitrate, Avc.BASELINE, Audio.NONE, 0))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel3, level(800, 480, 25, 2_000_000))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel31, level(1280, 720, 30, 2_560_000))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel32, level(1280, 720, 60, 8_000_000))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel4, level(1920, 1080, 30, 8_000_000))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel42, level(1920, 1080, 60, 12_000_000))
        assertEquals(MediaCodecInfo.CodecProfileLevel.AVCLevel52, level(4096, 2304, 60, 40_000_000))
    }

    @Test @Config(shadows = [EncoderState::class])
    fun encoderThatRefusesTheProfileFallsBackToItsDefaults() {
        val f = Format(1280, 720, 30, 2_560_000, Avc.BASELINE, Audio.NONE, 0)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val shadow = Shadow.extract<EncoderState>(codec)
        configureEncoder(codec, f)
        assertEquals(1, shadow.formats.size)
        shadow.refuseProfile = true
        configureEncoder(codec, f)
        assertEquals(3, shadow.formats.size)
        val fallback = shadow.formats.last()
        assertFalse(fallback.containsKey(MediaFormat.KEY_PROFILE))
        assertFalse(fallback.containsKey(MediaFormat.KEY_LEVEL))
        assertEquals(2_560_000, fallback.getInteger(MediaFormat.KEY_BIT_RATE))
        assertEquals(30, fallback.getInteger(MediaFormat.KEY_FRAME_RATE))
    }
}
