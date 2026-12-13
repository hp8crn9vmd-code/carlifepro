package carlife.phone.sdk

import android.hardware.usb.UsbAccessory
import carlife.phone.protocol.*
import carlife.phone.session.SessionConfig
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

internal fun routes() = Routes(SessionConfig(DeviceInfo(brand = "test", model = "simulator", sdk = "35", sdkInt = 35)))

@Suppress("DEPRECATION")
internal fun accessory(valid: Boolean) =
    UsbAccessory("Baidu", if (valid) "CarLife" else "unknown", "test", "1.0.0", null, null)

class ReceiverTest {
    private val loop = InetAddress.getByName("127.0.0.1") as Inet4Address

    @Test(timeout = 15000) fun rejectionFollowedByCloseCannotReconnect() {
        ServerSocket(0, 2, loop).use { server ->
            server.soTimeout = 2000
            repeat(20) {
                val session = ProjectionSession(routes().debug(Mode.USB_DEBUGGING, server.localPort), object : Listener {}).start()
                server.accept().use { socket ->
                    val response = Wire.cmdInner(MsgType.HU_AUTHEN_RESULT, byteArrayOf(8, 0))
                    for (part in Wire.writeSequence(Channel.CMD, response)) socket.getOutputStream().write(part)
                    socket.shutdownOutput()
                    socket.soTimeout = 1000
                    while (socket.getInputStream().read() >= 0) Unit
                }
                assertTrue(session.awaitClosed(1000))
                assertEquals(Reason.REJECTED, session.state.reason)
                assertEquals(1, session.state.attempt)
            }
        }
    }

    @Test fun missingGreetingTimesOutAndStops() {
        ServerSocket(0, 2, loop).use { server ->
            server.soTimeout = 3000
            val route = Routes(SessionConfig(DeviceInfo()), 150).debug(Mode.USB_DEBUGGING, server.localPort)
            val session = ProjectionSession(route, object : Listener {}, 1).start()
            repeat(2) {
                server.accept().use { it.soTimeout = 2000; assertEquals(-1, it.getInputStream().read()) }
            }
            assertTrue(session.awaitClosed(1000))
            assertEquals(Reason.TIMEOUT, session.state.reason)
            assertEquals(2, session.state.attempt)
        }
    }

    @Test fun cancellationReleasesAllSixListeners() {
        repeat(3) {
            val session = ProjectionSession(routes().wireless(loop, loop), object : Listener {}).start()
            Thread.sleep(100)
            session.close()
            assertTrue(session.awaitClosed(2000))
            assertEquals(Reason.CANCELLED, session.state.reason)
            assertEquals(1, session.state.attempt)
        }
    }

    @Test(timeout = 45000) fun bothTunnelsAndNativeTcp6() {
        for (mode in listOf(Mode.USB_DEBUGGING, Mode.WIRELESS_DEBUGGING, Mode.WIRELESS)) exercise(mode)
    }

    private fun exercise(mode: Mode) {
        val wifi = mode == Mode.WIRELESS
        val port = ServerSocket(0, 1, loop).use { it.localPort }
        val peer = File("../CarLife-Phone-Lib/tools/headunit-emulator/carlife_hu.py").absolutePath
        val dir = Files.createTempDirectory("carlife-sdk").toFile()
        val summary = File(dir, "result.json")
        val log = File(dir, "log")
        val out = AtomicReference<Output>()
        val taps = AtomicInteger()
        val event = object : Listener {
            override fun onTouch(touch: Touch) { if (touch.points.isNotEmpty()) taps.incrementAndGet() }
            override fun onStream(output: Output) { out.set(output) }
        }
        val endpoint = if (wifi) routes().wireless(loop, loop) else routes().debug(mode, port)
        val session = ProjectionSession(endpoint, event, 0)
        if (wifi) session.start()
        val p = ProcessBuilder("python3", "-u", peer, "--host", "127.0.0.1", "--port", port.toString(),
            "--transport", if (wifi) "tcp6" else "stream", "--duration", "2.5", "--size", "1280x720",
            "--touch-test", "--touch-delay", "0.1", "--out", dir.absolutePath, "--summary-json", summary.absolutePath)
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            if (!wifi) {
                val deadline = System.nanoTime() + 3_000_000_000
                while (!log.readText().contains("listening on") && p.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
                session.start()
            }
            val until = System.nanoTime() + 8_000_000_000
            var index = 0
            val frame = Hex.parse("00 00 00 01 65 88 84 00 11")
            val config = Hex.parse("00 00 00 01 67 42 80 1F AB 00 00 00 01 68 CE 3C 80")
            while (p.isAlive && System.nanoTime() < until) {
                out.get()?.let {
                    if (index == 0) it.configure(config)
                    it.video(frame, index * 33333L, true)
                    it.audio(ByteArray(1920), index * 33333L)
                    index++
                }
                Thread.sleep(33)
            }
            assertTrue(session.diagnostics().toString(), p.waitFor(1, TimeUnit.SECONDS))
            assertEquals(0, p.exitValue())
            assertTrue(session.awaitClosed(2000))
            val result = summary.readText()
            assertTrue(result.contains("\"auth\": \"AUTH OK\""))
            assertTrue(result.contains("\"connected\": " + if (wifi) "6" else "1"))
            assertTrue(result.contains("0x00030006"))
            assertTrue(Regex("\"frames\": [1-9]").containsMatchIn(result))
            assertTrue(taps.get() > 0)
            assertEquals(1280, out.get().format.width)
            assertEquals(0L, session.diagnostics().callbackErrors)
            assertFalse(out.get().active)
            println("$mode verified authentication, H.264 framing, PCM and touch")
        } finally {
            session.close()
            p.destroyForcibly().waitFor()
            dir.deleteRecursively()
        }
    }
}
