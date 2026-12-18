import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.InnerCodec
import carlife.phone.transport.StreamTransport
import carlife.phone.transport.Tcp6Listener
import carlife.phone.transport.Tcp6Ports
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/*
 * QA-19 A/V synchronization. One producer thread emits real H.264 frames at 30 fps and 48 kHz stereo PCM in 10 ms
 * buffers on one absolute schedule, like a phone that captures screen and sound together. Every second, a "flash"
 * (the key frame at that second) and a "tick" (the audio buffer at that second, marked by its content) leave the
 * producer at the same instant. The head unit side, built on the production FrameParser, timestamps both on arrival.
 * Skew = tick arrival - flash arrival (positive: audio late). CarLife carries no presentation timestamps that a head
 * unit could align on (VIDEO_DATA has whole seconds, MEDIA_DATA wall-clock ms), so arrival skew is what a head unit
 * that plays on arrival shows.
 *  A. Steady link, 20 s: skew p95, drift (least-squares slope), initial delay of the first flash and tick.
 *  B. Slow link: the head unit reads at half the video rate for 4 s, then at full speed. Skew during the slow link is
 *     reported; after recovery it must meet the steady criteria again.
 *  C. Pause and resume: the head unit pauses the video and the phone pauses the music for 2 s, then both resume.
 *  D. Reconnect: the link closes and a new session starts; the same producer clock continues.
 *  E. Part B over wireless CarLife (WifiTransport, one socket per channel, a shared read rate): video and audio no
 *     longer share one queue. The video backlog is bounded (500 ms) while the audio queue holds up to 180 messages,
 *     so on a slow link the sound falls behind the picture. Reported (owner decision: documented, no engine change),
 *     then the steady criteria before and after.
 */

private object Criteria {
    const val SKEW_P95_MS = 80.0       // roadmap lab target, |skew|
    const val DRIFT_MS_PER_S = 1.0     // |slope| of skew over time
    const val INITIAL_DELAY_MS = 150.0 // start of production -> first flash and first tick at the head unit
}

private class Stream(val csd: ByteArray, val frames: List<ByteArray>)

private fun nals(d: ByteArray): List<ByteArray> {
    val starts = ArrayList<Int>()
    var i = 0
    while (i + 2 < d.size) {
        if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
            starts += if (i > 0 && d[i - 1].toInt() == 0 && (starts.isEmpty() || starts.last() < i - 1)) i - 1 else i
            i += 3
        } else i++
    }
    return starts.indices.map { d.copyOfRange(starts[it], if (it + 1 < starts.size) starts[it + 1] else d.size) }
}

private fun nalType(n: ByteArray) = n[if (n[2].toInt() == 1) 3 else 4].toInt() and 0x1F
private fun firstMbZero(n: ByteArray) = n[(if (n[2].toInt() == 1) 3 else 4) + 1].toInt() and 0x80 != 0

private fun load(file: File): Stream {
    val csd = ByteArrayOutputStream()
    val frames = ArrayList<ByteArray>()
    var cur = ByteArrayOutputStream()
    var vcl = false
    for (n in nals(file.readBytes())) {
        val t = nalType(n)
        if (vcl && (t in listOf(6, 7, 8, 9) || (t in 1..5 && firstMbZero(n)))) {
            frames += cur.toByteArray(); cur = ByteArrayOutputStream(); vcl = false
        }
        if (t == 7 || t == 8) {
            if (frames.isEmpty()) csd.write(n)
            continue
        }
        cur.write(n)
        if (t in 1..5) vcl = true
    }
    if (vcl) frames += cur.toByteArray()
    return Stream(csd.toByteArray(), frames)
}

private fun now() = System.nanoTime()
private fun pct(v: List<Double>, p: Double): Double = v.sorted().let { if (it.isEmpty()) 0.0 else it[minOf(it.size - 1, (p * it.size).toInt())] }

private const val AUDIO_BYTES = 480 * 4 // 10 ms of 48 kHz stereo 16-bit
private const val TICK: Byte = 0x55

/** Head unit side: arrival times of VIDEO_DATA and of MEDIA_DATA ticks, and an optional read rate limit. */
private abstract class Hu {
    val video = ArrayList<Long>()
    val ticks = ArrayList<Long>()
    @Volatile var rate = 0L // bytes per second over all sockets, 0 = full speed
    private var start = now()
    private var count = 0L

    abstract fun cmd(type: Int, body: ByteArray? = null)
    abstract fun close()

    fun record(ch: Int, inner: ByteArray) {
        if (ch != Channel.VIDEO && ch != Channel.MEDIA) return
        val m = Wire.parseData(inner) ?: return
        val t = now()
        synchronized(this) {
            if (m.type == MsgType.VIDEO_DATA && m.data.isNotEmpty()) video += t
            if (m.type == MsgType.MEDIA_DATA && m.data.isNotEmpty() && m.data[0] == TICK) ticks += t
        }
    }

    /** Called after reading [n] bytes from any socket: sleeps to hold the shared read rate. */
    fun throttle(n: Int) {
        val wait = synchronized(this) {
            val r = rate
            if (r <= 0) { start = now(); count = 0; return }
            count += n
            start + count * 1_000_000_000L / r - now()
        }
        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
    }
}

/** USB-like: one socket, outer frames, production FrameParser. */
private class StreamHu(val socket: Socket) : Hu() {
    private val parser = FrameParser()

    init {
        Thread({
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    parser.feed(buf, 0, n) { ch, inner -> record(ch, inner) }
                    throttle(n)
                }
            } catch (_: Exception) {
            }
        }, "qa19-head-unit").apply { isDaemon = true; start() }
    }

    override fun cmd(type: Int, body: ByteArray?) = synchronized(socket) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) socket.getOutputStream().write(part)
        socket.getOutputStream().flush()
    }

    override fun close() { runCatching { socket.close() } }
}

/** Wireless CarLife: six sockets, one per channel, inner messages read with the production InnerCodec. */
private class WifiHu(val sockets: Map<Int, Socket>) : Hu() {
    init {
        for ((ch, sock) in sockets) Thread({
            try {
                val din = DataInputStream(BufferedInputStream(sock.getInputStream(), 4096))
                while (true) {
                    val inner = InnerCodec.read(ch, din) ?: break
                    record(ch, inner)
                    throttle(inner.size)
                }
            } catch (_: Exception) {
            }
        }, "qa19-wifi-${Channel.name(ch)}").apply { isDaemon = true; start() }
    }

    override fun cmd(type: Int, body: ByteArray?) {
        val s = sockets.getValue(Channel.CMD)
        synchronized(s) { s.getOutputStream().write(Wire.cmdInner(type, body)); s.getOutputStream().flush() }
    }

    override fun close() { sockets.values.forEach { runCatching { it.close() } } }
}

private class Link(wifi: Boolean = false) : AutoCloseable {
    private val closers = ArrayList<AutoCloseable>()
    val hu: Hu
    val l = RecordingListener()
    val s: CarLifeSession

    init {
        val transport: carlife.phone.transport.Transport
        if (wifi) {
            val loop = InetAddress.getLoopbackAddress()
            val listener = Tcp6Listener(loop, Tcp6Ports.DEFAULT.mapValues { 0 }, dataPort = null, peerOk = { it == loop }).open()
            closers += AutoCloseable { listener.close() }
            val task = FutureTask { listener.await(5000, "qa19") }
            Thread(task).apply { isDaemon = true; start() }
            val socks = Tcp6Ports.DEFAULT.keys.associateWith { ch ->
                Socket().apply { receiveBufferSize = 16 * 1024; connect(InetSocketAddress(loop, listener.boundPort(ch)), 2000) }
            }
            transport = task.get(5, TimeUnit.SECONDS)
            hu = WifiHu(socks)
        } else {
            val server = ServerSocket().apply {
                receiveBufferSize = 16 * 1024
                bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1)
            }
            closers += server
            val phone = Socket().apply {
                sendBufferSize = 16 * 1024
                connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort))
            }
            hu = StreamHu(server.accept())
            transport = StreamTransport.fromSocket(phone)
        }
        s = CarLifeSession(transport, SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = false), l)
        s.start()
        hu.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0")
        hu.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic("12345678"))
        l.await("identified")
        hu.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        l.await("video config")
        hu.cmd(MsgType.VIDEO_ENCODER_START)
        l.await("video start")
        check(s.audioInit(AudioStream.MEDIA, 48_000, 2))
    }

    override fun close() {
        s.close()
        hu.close()
        closers.forEach { runCatching { it.close() } }
    }
}

/** What the producer sent: per second n, whether the flash (frame 30n) and tick (buffer 100n) were accepted. */
private class Run(val start: Long) {
    val videoAccepted = ArrayList<Int>() // frame indices accepted, in order
    val flashSent = HashMap<Int, Long>()
    val tickSent = HashMap<Int, Long>()
    var audioRefused = 0
}

/**
 * Produces [seconds] of video and audio on one schedule starting at [run].start + [offsetS]. [onSecond] runs at the
 * start of each second (before its flash and tick).
 */
private fun produce(link: Link, st: Stream, run: Run, fromS: Int, seconds: Int, onSecond: (Int) -> Unit = {}) {
    val silence = ByteArray(AUDIO_BYTES)
    val tick = ByteArray(AUDIO_BYTES) { TICK }
    var v = fromS * 30
    var a = fromS * 100
    val vEnd = (fromS + seconds) * 30
    val aEnd = (fromS + seconds) * 100
    while (v < vEnd || a < aEnd) {
        val vDue = run.start + v * 1_000_000_000L / 30
        val aDue = run.start + a * 10_000_000L
        val video = v < vEnd && (a >= aEnd || vDue <= aDue)
        val due = if (video) vDue else aDue
        while (due - now() > 0) {
            val w = due - now()
            if (w > 2_000_000) Thread.sleep((w - 1_000_000) / 1_000_000) else Thread.onSpinWait()
        }
        if (video) {
            if (v % 30 == 0) onSecond(v / 30)
            if (v == fromS * 30) link.s.setCodecConfig(st.csd)
            val t = now()
            if (link.s.sendVideoFrame(st.frames[v % st.frames.size])) {
                run.videoAccepted += v
                if (v % 30 == 0) run.flashSent[v / 30] = t
            }
            v++
        } else {
            val isTick = a % 100 == 0
            val t = now()
            if (link.s.audioData(AudioStream.MEDIA, if (isTick) tick else silence)) {
                if (isTick) run.tickSent[a / 100] = t
            } else run.audioRefused++
            a++
        }
    }
}

private class Skews(val bySecond: Map<Int, Double>, val firstFlashMs: Double?, val firstTickMs: Double?)

/** Pairs flashes and ticks per second; [firstSecond] anchors the initial delay. */
private fun skews(link: Link, run: Run, firstSecond: Int, firstDue: Long): Skews {
    Thread.sleep(1500)
    val (video, ticks) = synchronized(link.hu) { link.hu.video.toList() to link.hu.ticks.toList() }
    check(video.size == run.videoAccepted.size) { "${run.videoAccepted.size} frames accepted, ${video.size} arrived" }
    val flashAt = HashMap<Int, Long>()
    run.videoAccepted.forEachIndexed { i, f -> if (f % 30 == 0) flashAt[f / 30] = video[i] }
    val tickSeconds = run.tickSent.keys.sorted()
    check(ticks.size == tickSeconds.size) { "${tickSeconds.size} ticks accepted, ${ticks.size} arrived" }
    val tickAt = tickSeconds.zip(ticks).toMap()
    val out = HashMap<Int, Double>()
    for ((n, tv) in flashAt) tickAt[n]?.let { ta -> out[n] = (ta - tv) / 1e6 }
    return Skews(out, flashAt[firstSecond]?.let { (it - firstDue) / 1e6 }, tickAt[firstSecond]?.let { (it - firstDue) / 1e6 })
}

private fun slope(points: List<Pair<Int, Double>>): Double {
    val n = points.size.toDouble()
    val mx = points.sumOf { it.first } / n
    val my = points.sumOf { it.second } / n
    val sxx = points.sumOf { (it.first - mx) * (it.first - mx) }
    return if (sxx == 0.0) 0.0 else points.sumOf { (it.first - mx) * (it.second - my) } / sxx
}

private fun describe(v: Collection<Double>) =
    "p95 |skew| %.1f ms, max |skew| %.1f ms, mean %+.1f ms".format(pct(v.map { Math.abs(it) }, 0.95), v.maxOf { Math.abs(it) }, v.average())

private fun checkSteady(name: String, s: Map<Int, Double>, seconds: IntRange, minPairs: Int) {
    val v = seconds.mapNotNull { n -> s[n]?.let { n to it } }
    check(v.size >= minPairs) { "$name: only ${v.size} flash/tick pairs" }
    val p95 = pct(v.map { Math.abs(it.second) }, 0.95)
    val drift = slope(v)
    println("QA-19 $name: ${v.size} pairs, ${describe(v.map { it.second })}, drift %+.2f ms/s".format(drift))
    check(p95 <= Criteria.SKEW_P95_MS) { "$name: skew" }
    check(Math.abs(drift) <= Criteria.DRIFT_MS_PER_S) { "$name: drift" }
}

private fun partA(st: Stream): Int {
    Link().use { link ->
        val run = Run(now() + 50_000_000)
        produce(link, st, run, 0, 20)
        val s = skews(link, run, 0, run.start)
        println("QA-19 A initial delay: first flash %.1f ms, first tick %.1f ms after production started; audio refused: ${run.audioRefused}".format(s.firstFlashMs, s.firstTickMs))
        check(checkNotNull(s.firstFlashMs) <= Criteria.INITIAL_DELAY_MS && checkNotNull(s.firstTickMs) <= Criteria.INITIAL_DELAY_MS) { "initial delay" }
        check(run.audioRefused == 0)
        checkSteady("A steady 20 s", s.bySecond, 0 until 20, 20)
    }
    return 1
}

private fun partB(st: Stream, wifi: Boolean = false): Int {
    val tag = if (wifi) "E Wi-Fi" else "B"
    Link(wifi).use { link ->
        val run = Run(now() + 50_000_000)
        val videoRate = st.frames.sumOf { it.size.toLong() } * 30 / st.frames.size
        produce(link, st, run, 0, 16) { n ->
            if (n == 3) link.hu.rate = videoRate / 2
            if (n == 7) link.hu.rate = 0
        }
        val s = skews(link, run, 0, run.start)
        val slow = (3 until 7).mapNotNull { s.bySecond[it] }
        val flashesLost = (3 until 7).count { it !in run.flashSent }
        println("QA-19 $tag slow link (half the video rate, seconds 3-6): ${slow.size} pairs, ${if (slow.isEmpty()) "no pair" else describe(slow)}; flashes refused by back-pressure: $flashesLost of 4; audio refused: ${run.audioRefused}")
        checkSteady("$tag before the slow link (seconds 0-2)", s.bySecond, 0 until 3, 3)
        checkSteady("$tag after recovery (seconds 9-15)", s.bySecond, 9 until 16, 6)
    }
    return 1
}

private fun partC(st: Stream): Int {
    Link().use { link ->
        val run = Run(now() + 50_000_000)
        produce(link, st, run, 0, 5)
        link.hu.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        link.l.await("video pause")
        check(link.s.mediaPause())
        Thread.sleep(2000)
        link.hu.cmd(MsgType.VIDEO_ENCODER_START)
        check(link.s.mediaResume())
        // The producer clock continues: seconds 7-16 follow the 2 s pause.
        produce(link, st, run, 7, 10)
        val s = skews(link, run, 0, run.start)
        checkSteady("C before pause (seconds 0-4)", s.bySecond, 0 until 5, 5)
        checkSteady("C after resume (seconds 7-16)", s.bySecond, 7 until 17, 9)
    }
    return 1
}

private fun partD(st: Stream): Int {
    val start = now() + 50_000_000
    Link().use { link ->
        val run = Run(start)
        produce(link, st, run, 0, 5)
        checkSteady("D first session", skews(link, run, 0, run.start).bySecond, 0 until 5, 5)
    }
    // A new link and session; the same producer clock continues 1 s later.
    Link().use { link ->
        val run = Run(start)
        produce(link, st, run, 7, 10)
        val s = skews(link, run, 7, start + 7_000_000_000L)
        println("QA-19 D after reconnect: first flash %.1f ms, first tick %.1f ms after production resumed".format(s.firstFlashMs, s.firstTickMs))
        check(checkNotNull(s.firstFlashMs) <= Criteria.INITIAL_DELAY_MS && checkNotNull(s.firstTickMs) <= Criteria.INITIAL_DELAY_MS) { "initial delay after reconnect" }
        checkSteady("D after reconnect (seconds 7-16)", s.bySecond, 7 until 17, 10)
    }
    return 1
}

fun main(args: Array<String>) {
    val st = load(File(args[0], "base.h264"))
    check(st.frames.size == 90 && st.frames.indices.all { (it % 30 == 0) == carlife.phone.video.AnnexB.isKeyFrame(st.frames[it]) })
    println("QA-19 criteria: p95 |audio - video arrival skew| <= ${Criteria.SKEW_P95_MS} ms, |drift| <= ${Criteria.DRIFT_MS_PER_S} ms/s, first flash and tick <= ${Criteria.INITIAL_DELAY_MS} ms after production starts; slow-link skew reported, then the criteria again after recovery")
    val n = partA(st) + partB(st) + partC(st) + partD(st) + partB(st, wifi = true)
    check(n == 5)
    println("QA-19 PASS: steady, slow link with recovery, pause/resume, reconnect, and the slow link over wireless (six sockets)")
    println("QA-19 LIMITATION: arrival skew at the head unit socket on loopback; head unit decode, audio buffering and playback latency (which dominate real lip sync) are not covered; no physical vehicle")
}
