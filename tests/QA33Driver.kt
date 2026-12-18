package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/*
 * QA-33 driver: exercises the reachable SDK API end to end on the loopback debug route. It runs twice in CI, on the
 * plain classes and on the same program after R8 (minified, optimized, obfuscated with the app's default rules and
 * only this main kept), and must pass on both. Covered: Routes/SessionConfig/DeviceInfo construction and copy, the
 * negotiation, Output configure/video/audio, frames reaching a FrameParser head unit, touches through Touch.fit, key
 * frame requests, PAUSE/START, link loss and reconnect with the retry budget, close, diagnostics, enum valueOf/entries
 * and data class equality.
 */

private class HeadUnit : AutoCloseable {
    val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8) }
    val links = LinkedBlockingQueue<Socket>()
    val video = AtomicInteger()
    val audio = AtomicInteger()

    init {
        Thread({
            try {
                while (true) {
                    val s = server.accept()
                    s.tcpNoDelay = true
                    Thread({
                        val parser = FrameParser()
                        val b = ByteArray(65536)
                        runCatching {
                            while (true) {
                                val n = s.getInputStream().read(b)
                                if (n < 0) break
                                parser.feed(b, 0, n) { ch, inner ->
                                    if (ch == Channel.VIDEO && Wire.parseData(inner)?.type == MsgType.VIDEO_DATA) video.incrementAndGet()
                                    if (ch == Channel.MEDIA) audio.incrementAndGet()
                                }
                            }
                        }
                    }, "qa33-hu").apply { isDaemon = true; start() }
                    cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                    cmd(s, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
                    cmd(s, MsgType.VIDEO_ENCODER_START)
                    links += s
                }
            } catch (_: IOException) {
            }
        }, "qa33-accept").apply { isDaemon = true; start() }
    }

    fun cmd(s: Socket, type: Int, body: ByteArray? = null, channel: Int = Channel.CMD) = synchronized(s) {
        for (p in Wire.writeSequence(channel, Wire.cmdInner(type, body))) s.getOutputStream().write(p)
        s.getOutputStream().flush()
    }

    override fun close() { server.close() }
}

private val CSD = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
private fun frame(key: Boolean) = ByteArray(4000).also { it[3] = 1; it[4] = if (key) 0x65 else 0x41; it[5] = 0x88.toByte() }

private fun until(ms: Long, what: String, ok: () -> Boolean) {
    val end = System.nanoTime() + ms * 1_000_000
    while (!ok()) { check(System.nanoTime() < end) { "timed out: $what" }; Thread.sleep(2) }
}

fun main() {
    // Enums, data classes and copies survive minification with their behaviour.
    check(Reason.valueOf("LOST") == Reason.LOST && Phase.entries.size == 8 && Mode.entries.last() == Mode.WIRELESS)
    val config = SessionConfig(DeviceInfo(brand = "qa33", model = "driver"), contentEncryption = false)
    check(config.copy(adaptiveBitrate = false) != config && config.copy() == config && config.deviceInfo.brand == "qa33")
    val touch = Touch(0, 1280, 720, listOf(Point(4, 640, 360)))
    check(touch.fit(1280, 720) == touch && touch.fit(720, 1280)!!.points.single().id == 4)

    val hu = HeadUnit()
    val routes = Routes(config, 5_000)
    var sessions = 0
    var reconnects = 0
    var touches = 0
    var keyRequests = 0
    repeat(40) { i ->
        val outputs = LinkedBlockingQueue<Output>()
        val got = LinkedBlockingQueue<Touch>()
        val events = LinkedBlockingQueue<Event>()
        val keys = AtomicInteger()
        val s = ProjectionSession(routes.debug(Mode.USB_DEBUGGING, hu.server.localPort), object : Listener {
            override fun onEvent(event: Event) { events += event }
            override fun onStream(output: Output) { outputs += output }
            override fun onKeyFrameRequest() { keys.incrementAndGet() }
            override fun onTouch(touch: Touch) { got += touch }
        }, retries = 1).start()
        val drops = if (i % 4 == 0) 3 else 0 // more drops than the retry budget: each recovers (CLP-IMP-08)
        var link = checkNotNull(hu.links.poll(5, TimeUnit.SECONDS)) { "no link" }
        for (round in 0..drops) {
            val out = checkNotNull(outputs.poll(5, TimeUnit.SECONDS)) { "never played (session $i round $round)" }
            check(out.active && out.format.width > 0 && out.targetBitrate > 0)
            check(out.configure(CSD))
            val v0 = hu.video.get()
            check(out.video(frame(true), 0, true))
            for (k in 1..30) out.video(frame(false), k * 33_333L, false)
            if (out.format.audio == Audio.PCM16_LE) repeat(5) { out.audio(ByteArray(out.format.sampleRate / 100 * 4), it * 10_000L) }
            until(5_000, "frames") { hu.video.get() >= v0 + 31 }
            hu.cmd(link, MsgType.TOUCH_ACTION, PbWriter().int32(1, 0).int32(2, 100).int32(3, 200).toByteArray(), Channel.TOUCH)
            hu.cmd(link, MsgType.TOUCH_ACTION, PbWriter().int32(1, 1).int32(2, 100).int32(3, 200).toByteArray(), Channel.TOUCH)
            val t = checkNotNull(got.poll(5, TimeUnit.SECONDS)) { "touch lost" }
            check(t.points.isNotEmpty() && t.fit(1280, 720) != null)
            checkNotNull(got.poll(5, TimeUnit.SECONDS))
            touches += 2
            if (round == 0 && i % 5 == 1) {
                hu.cmd(link, MsgType.VIDEO_ENCODER_PAUSE)
                until(5_000, "paused") { !out.active }
                hu.cmd(link, MsgType.VIDEO_ENCODER_START)
                val again = checkNotNull(outputs.poll(5, TimeUnit.SECONDS)) { "no output after START" }
                check(again.configure(CSD) && again.video(frame(true), 2_000_000, true))
                until(3_000, "key frame request") { keys.get() > 0 }
            }
            if (round < drops) {
                link.close()
                link = checkNotNull(hu.links.poll(5, TimeUnit.SECONDS)) { "no reconnect" }
                reconnects++
            }
        }
        keyRequests += keys.get()
        s.close()
        check(s.awaitClosed(5_000)) { "close" }
        check(s.state.phase == Phase.CLOSED && s.state.reason == Reason.CANCELLED) { "ended ${s.state}" }
        val d = s.diagnostics()
        check(d.mode == Mode.USB_DEBUGGING && d.videoFrames >= 31 && d.callbackErrors == 0L) { "diagnostics $d" }
        check(d.events.any { it.phase == Phase.PLAYING } && events.isNotEmpty())
        sessions++
        link.close()
    }
    hu.close()
    println("QA-33 driver PASS: $sessions sessions, $reconnects reconnects (3 per session beyond a retry budget of 1), " +
        "$touches touches, ${hu.video.get()} video frames, ${hu.audio.get()} audio packets, $keyRequests key frame requests; " +
        "enums, data classes and Touch.fit intact")
}
