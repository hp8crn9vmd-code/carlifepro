package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/*
 * QA-28 latency benchmark on the public SDK route (Routes.debug, one TCP stream on loopback) against a head unit that
 * reads with the production FrameParser. Times are System.nanoTime on one machine. Recorded per sample:
 *  connect     start() -> the head unit accepts the link
 *  handshake   accept -> CONNECTED (the phone accepted HU_PROTOCOL_VERSION)
 *  to playing  CONNECTED -> the Output is handed to the app (INIT and START sent right after the greeting)
 *  first frame Output handed out -> its first key frame read by the head unit
 *  frame       a 6 KB frame given to the Output -> read by the head unit (steady 30 fps)
 *  touch       the head unit writes TOUCH_ACTION -> the app's onTouch
 *  reconnect   the head unit drops the link -> the next Output (includes the SDK's 250 ms first-retry backoff)
 * Two runs back to back; P50/P95/P99, sample sizes, runner and transport are printed. Criteria (sanity bounds on
 * loopback, not physical claims): P99 handshake and first frame <= 250 ms, P99 frame and touch <= 100 ms, P99
 * reconnect <= 1,000 ms, and each P50 of run 2 within 3x of run 1 (or within 1 ms).
 */

private class Hu(val server: ServerSocket) : AutoCloseable {
    val accepted = LinkedBlockingQueue<Pair<Socket, Long>>()
    val arrivals = ConcurrentHashMap<Int, Long>()

    init {
        Thread({
            try {
                while (true) {
                    val s = server.accept()
                    val t = System.nanoTime()
                    s.tcpNoDelay = true
                    Thread({
                        val parser = FrameParser()
                        val b = ByteArray(65536)
                        runCatching {
                            while (true) {
                                val n = s.getInputStream().read(b)
                                if (n < 0) break
                                val now = System.nanoTime()
                                parser.feed(b, 0, n) { ch, inner ->
                                    if (ch == Channel.VIDEO) Wire.parseData(inner)?.takeIf { it.type == MsgType.VIDEO_DATA && it.data.size > 24 }
                                        ?.let { arrivals.putIfAbsent(Wire.u32(it.data, it.data.size - 4), now) }
                                }
                            }
                        }
                    }, "qa28-hu-read").apply { isDaemon = true; start() }
                    cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                    cmd(s, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
                    cmd(s, MsgType.VIDEO_ENCODER_START)
                    accepted += s to t
                }
            } catch (_: IOException) {
            }
        }, "qa28-accept").apply { isDaemon = true; start() }
    }

    fun cmd(s: Socket, type: Int, body: ByteArray? = null, channel: Int = Channel.CMD) = synchronized(s) {
        for (p in Wire.writeSequence(channel, Wire.cmdInner(type, body))) s.getOutputStream().write(p)
        s.getOutputStream().flush()
    }

    override fun close() = runCatching { server.close() }.let { }
}

/** A frame whose last 4 bytes carry [seq]; key frames carry SPS + PPS. */
private fun frame(seq: Int, key: Boolean, size: Int = 6_000): ByteArray {
    val f = ByteArray(size)
    var o = 0
    if (key) for (b in byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())) f[o++] = b
    f[o + 3] = 1; f[o + 4] = if (key) 0x65 else 0x41; f[o + 5] = 0x88.toByte()
    Wire.putU32(f, size - 4, seq)
    return f
}

private class Stats(val name: String) {
    val ms = CopyOnWriteArrayList<Double>()
    fun add(ns: Long) { ms += ns / 1e6 }
    fun pct(p: Double): Double = ms.sorted().let { it[minOf(it.size - 1, (p * it.size).toInt())] }
    override fun toString() = "%-11s n=%-5d P50 %7.2f  P95 %7.2f  P99 %7.2f  max %7.2f ms".format(name, ms.size, pct(.5), pct(.95), pct(.99), ms.max())
}

/** Frame numbers are unique across runs: the head unit's arrival map is shared. */
private var seq = 1

private val METRICS = listOf("connect", "handshake", "to playing", "first frame", "frame", "touch", "reconnect")

private fun run(hu: Hu, sessions: Int, reconnects: Int): Map<String, Stats> {
    val st = METRICS.associateWith { Stats(it) }
    val routes = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), 5_000)
    for (i in 0 until sessions) {
        val outputs = LinkedBlockingQueue<Pair<Output, Long>>()
        val touches = LinkedBlockingQueue<Long>()
        var connectedAt = 0L
        val t0 = System.nanoTime()
        val session = ProjectionSession(routes.debug(Mode.USB_DEBUGGING, hu.server.localPort), object : Listener {
            override fun onEvent(event: Event) { if (event.phase == Phase.CONNECTED) connectedAt = System.nanoTime() }
            override fun onStream(output: Output) { outputs += output to System.nanoTime() }
            override fun onTouch(touch: Touch) { touches += System.nanoTime() }
        }, retries = 1).start()
        try {
            val (sock, acceptedAt) = checkNotNull(hu.accepted.poll(5, TimeUnit.SECONDS)) { "no link" }
            val (out, playingAt) = checkNotNull(outputs.poll(5, TimeUnit.SECONDS)) { "never played" }
            st.getValue("connect").add(acceptedAt - t0)
            st.getValue("handshake").add(connectedAt - acceptedAt)
            st.getValue("to playing").add(playingAt - connectedAt)
            val first = seq++
            check(out.video(frame(first, true), 0, true))
            while (hu.arrivals[first] == null) { check(System.nanoTime() - playingAt < 5_000_000_000L); Thread.onSpinWait() }
            st.getValue("first frame").add(hu.arrivals.getValue(first) - playingAt)
            repeat(20) { k ->
                val s = seq++
                val sent = System.nanoTime()
                if (out.video(frame(s, false), (k + 1) * 33_333L, false)) {
                    while (hu.arrivals[s] == null) { check(System.nanoTime() - sent < 5_000_000_000L); Thread.onSpinWait() }
                    st.getValue("frame").add(hu.arrivals.getValue(s) - sent)
                }
                if (k % 3 == 0) {
                    val tt = System.nanoTime()
                    hu.cmd(sock, MsgType.TOUCH_ACTION, PbWriter().int32(1, 0).int32(2, 100).int32(3, 100).toByteArray(), Channel.TOUCH)
                    hu.cmd(sock, MsgType.TOUCH_ACTION, PbWriter().int32(1, 1).int32(2, 100).int32(3, 100).toByteArray(), Channel.TOUCH)
                    val got = checkNotNull(touches.poll(5, TimeUnit.SECONDS)) { "touch lost" }
                    checkNotNull(touches.poll(5, TimeUnit.SECONDS))
                    st.getValue("touch").add(got - tt)
                }
                Thread.sleep(30)
            }
            if (i < reconnects) {
                val drop = System.nanoTime()
                sock.close()
                val (_, again) = checkNotNull(outputs.poll(5, TimeUnit.SECONDS)) { "no reconnect" }
                st.getValue("reconnect").add(again - drop)
                hu.accepted.poll(5, TimeUnit.SECONDS)?.first?.close()
            }
        } finally {
            session.close()
            check(session.awaitClosed(5_000))
        }
    }
    return st
}

fun main() {
    val rt = ManagementFactory.getRuntimeMXBean()
    println("QA-28 runner: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, ${Runtime.getRuntime().availableProcessors()} CPUs, " +
        "${rt.vmName} ${rt.vmVersion}; transport: one TCP stream on loopback (Routes.debug, TCP_NODELAY on the head unit), no encryption")
    val hu = Hu(ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8) })
    run(hu, 20, 5) // warm-up, not recorded
    val runs = (1..2).map { r -> run(hu, 100, 40).also { st -> println("QA-28 run $r:"); st.values.forEach { println("  $it") } } }
    hu.close()
    val bounds = mapOf("handshake" to 250.0, "first frame" to 250.0, "frame" to 100.0, "touch" to 100.0, "reconnect" to 1_000.0)
    val failures = ArrayList<String>()
    for ((m, limit) in bounds) for ((i, st) in runs.withIndex()) if (st.getValue(m).pct(.99) > limit) failures += "run ${i + 1} $m P99 ${st.getValue(m).pct(.99)} > $limit ms"
    for (m in METRICS) {
        val a = runs[0].getValue(m).pct(.5)
        val b = runs[1].getValue(m).pct(.5)
        val ok = kotlin.math.abs(a - b) <= 1.0 || (b <= 3 * a && a <= 3 * b)
        println("QA-28 compare $m: P50 run 1 %.2f ms, run 2 %.2f ms%s".format(a, b, if (ok) "" else "  (outside 3x)"))
        if (!ok) failures += "$m P50 differs between runs"
    }
    check(failures.isEmpty()) { failures.joinToString("; ") }
    println("QA-28 PASS: 2 x 100 sessions (40 with a reconnect each run), all bounds met, repeated runs agree")
    println("QA-28 LIMITATION: loopback on one machine; no USB, Wi-Fi or head unit decode and display latency is included; " +
        "these numbers must not be read as physical latency (QA-41)")
}
