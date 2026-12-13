package carlife.phone.sdk

import android.hardware.usb.UsbAccessory
import carlife.phone.protocol.*
import carlife.phone.session.SessionConfig
import carlife.phone.transport.LanIface
import java.util.concurrent.LinkedBlockingQueue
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

    private fun java.net.Socket.sendCommand(type: Int, body: ByteArray? = null) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) getOutputStream().write(part)
    }

    @Test fun greetingThenSilenceTriggersRecovery() {
        ServerSocket(0, 2, loop).use { server ->
            server.soTimeout = 3000
            val endpoint = Routes(SessionConfig(DeviceInfo()), 350).debug(Mode.WIRELESS_DEBUGGING, server.localPort)
            val session = ProjectionSession(endpoint, object : Listener {}, 1).start()
            server.accept().use { first ->
                first.sendCommand(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                first.soTimeout = 2500
                while (first.getInputStream().read() >= 0) Unit
            }
            server.accept().use { second ->
                second.sendCommand(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                second.sendCommand(MsgType.MD_EXIT)
                assertTrue(session.awaitClosed(2000))
            }
            assertEquals(Reason.DISCONNECTED, session.state.reason)
            assertEquals(2, session.state.attempt)
            assertTrue(session.diagnostics().events.any { it.phase == Phase.RETRYING && it.reason == Reason.TIMEOUT })
        }
    }

    @Test fun adaptiveDisplayPauseRateAndResumeInvalidateOldOutputs() {
        ServerSocket(0, 2, loop).use { server ->
            server.soTimeout = 3000
            val streams = LinkedBlockingQueue<Output>()
            val states = LinkedBlockingQueue<Phase>()
            val callback = object : Listener {
                override fun onStream(output: Output) { streams.offer(output) }
                override fun onEvent(event: Event) { states.offer(event.phase) }
            }
            val endpoint = routes().debug(Mode.USB_DEBUGGING, server.localPort)
            ProjectionSession(endpoint, callback, 0).start().use { session ->
                server.accept().use { socket ->
                    socket.sendCommand(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(4, 0))
                    socket.sendCommand(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1920, 720, 30))
                    socket.sendCommand(MsgType.VIDEO_ENCODER_START)
                    val first = checkNotNull(streams.poll(2, TimeUnit.SECONDS))
                    assertEquals(1920, first.format.width)
                    assertEquals(720, first.format.height)
                    socket.sendCommand(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE, Msgs.frameRate(20))
                    val changed = checkNotNull(streams.poll(2, TimeUnit.SECONDS))
                    assertFalse(first.active)
                    assertEquals(20, changed.format.fps)
                    socket.sendCommand(MsgType.VIDEO_ENCODER_PAUSE)
                    while (checkNotNull(states.poll(2, TimeUnit.SECONDS)) != Phase.PAUSED) Unit
                    assertFalse(changed.active)
                    socket.sendCommand(MsgType.VIDEO_ENCODER_START)
                    assertTrue(checkNotNull(streams.poll(2, TimeUnit.SECONDS)).active)
                    socket.sendCommand(MsgType.MD_EXIT)
                    assertTrue(session.awaitClosed(2000))
                    assertEquals(Reason.DISCONNECTED, session.state.reason)
                }
            }
        }
    }

    private fun generateFrame(dir: File): ByteArray {
        val path = File(dir, "source.h264")
        val p = ProcessBuilder("ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i",
            "testsrc2=size=1280x720:rate=30", "-frames:v", "1", "-c:v", "libx264",
            "-profile:v", "baseline", "-preset", "ultrafast", "-f", "h264", path.absolutePath)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        check(p.waitFor() == 0)
        return path.readBytes()
    }

    private fun decodedHash(path: File): String {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-xerror", "-i", path.absolutePath, "-frames:v", "1",
            "-f", "hash", "-hash", "sha256", "-").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val text = p.inputStream.bufferedReader().readText().trim()
        check(p.waitFor() == 0 && text.startsWith("SHA256="))
        return text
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
        for (mode in Mode.entries) exercise(mode)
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
        val frame = generateFrame(dir)
        val approval = AtomicInteger()
        val endpoint = if (wifi) routes().wireless(LanIface("test", loop, 8, loop)) {
            approval.incrementAndGet()
            it == loop
        } else if (mode == Mode.USB_ONLY) routes().endpoint(mode) { run ->
            val socket = run.tunnel(port)
            carlife.phone.transport.StreamTransport(socket.getInputStream(), socket.getOutputStream(),
                closeAction = { socket.close() })
        } else routes().debug(mode, port)
        val session = ProjectionSession(endpoint, event, 0)
        val flags = if (wifi) arrayOf("--discover", "--bind-ip", "127.0.0.1", "--discover-timeout", "5") else emptyArray()
        val p = ProcessBuilder("python3", "-u", peer, "--host", "127.0.0.1", "--port", port.toString(),
            "--transport", if (wifi) "tcp6" else "stream", "--duration", "2.5", "--size", "1280x720",
            *flags, "--touch-test", "--touch-delay", "0.1", "--out", dir.absolutePath, "--summary-json", summary.absolutePath)
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            val deadline = System.nanoTime() + 3_000_000_000
            val ready = if (wifi) "waiting for beacon" else "listening on"
            while (!log.readText().contains(ready) && p.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
            session.start()
            val until = System.nanoTime() + 8_000_000_000
            var index = 0
            while (p.isAlive && System.nanoTime() < until) {
                out.get()?.let {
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
            if (wifi) {
                assertTrue(approval.get() > 0)
                assertTrue(result.contains("\"discovered_host\": \"127.0.0.1\""))
            }
            assertEquals(decodedHash(File(dir, "source.h264")), decodedHash(File(dir, "carlife_video.h264")))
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
