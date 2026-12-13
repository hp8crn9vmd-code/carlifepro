package carlife.phone.sdk

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.MediaFormat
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

    @Test fun negotiatedFormatReachesCodec() {
        val format = encoderFormat(Format(1920, 720, 25, 3200000, Avc.BASELINE, Audio.PCM16_LE, 48000))
        assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH))
        assertEquals(720, format.getInteger(MediaFormat.KEY_HEIGHT))
        assertEquals(25, format.getInteger(MediaFormat.KEY_FRAME_RATE))
        assertEquals(3200000, format.getInteger(MediaFormat.KEY_BIT_RATE))
    }
}
