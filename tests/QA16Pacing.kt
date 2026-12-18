import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import carlife.phone.video.AnnexB
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/*
 * QA-16 frame pacing. A producer thread emits real H.264 access units on an absolute schedule (like a surface
 * encoder) through CarLifeSession and a real StreamTransport over loopback TCP with small socket buffers. The head-unit
 * side timestamps every VIDEO_DATA it parses with the production FrameParser and can throttle or stop reading.
 * Measured: delivered FPS, inter-arrival jitter, send-to-receive latency, refused frames, overflow handling, key frame
 * recovery and write-stall signalling. Tolerances are fixed below before execution and printed with the results.
 */

private object Criteria {
    const val FPS_TOLERANCE = 0.02          // delivered FPS within +/-2 % of the target
    const val JITTER_P95_MS = 8.0           // |inter-arrival - period|
    const val JITTER_P99_MS = 20.0
    const val LATENCY_P95_MS = 15.0         // unloaded send call -> head unit has the whole frame
    // Slow reader at 150 KB/s: the session's 500 ms backlog target plus what cannot be refused at that rate, namely the
    // 64 KiB queue floor that always admits one key frame, about 64 KiB of loopback socket buffers and one ~50 KB key
    // frame in flight (~ 1.2 s more). The original engine measured 2.5 s here; see docs/QA-16-FRAME-PACING.md.
    const val CONGESTED_LATENCY_MAX_MS = 1_500.0
    const val RECOVERY_MS = 1_600.0         // reader back to full speed -> first new key frame at the head unit
    const val STALL_DETECT_MS = 2_000.0     // reader stopped -> onVideoStall(true) with writeStallMs = 1000
    const val STALL_RESUME_MS = 1_000.0     // reader resumed -> onVideoStall(false)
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
private fun ms(ns: Long) = ns / 1e6
private fun pct(v: List<Double>, p: Double): Double = v.sorted().let { if (it.isEmpty()) 0.0 else it[minOf(it.size - 1, (p * it.size).toInt())] }

private class HeadUnit(val socket: Socket) {
    val arrivals = ArrayList<Long>()
    val keyArrivals = ArrayList<Long>()
    private val bytes = ByteArrayOutputStream()
    @Volatile var rateBytesPerSec = 0L // 0 = unlimited
    @Volatile var stopped = false
    @Volatile var failure: Throwable? = null
    private val parser = FrameParser()

    init {
        Thread({
            val buf = ByteArray(4096)
            var windowStart = now()
            var windowBytes = 0L
            try {
                while (true) {
                    if (stopped) { Thread.sleep(1); continue }
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    parser.feed(buf, 0, n) { ch, inner -> onMessage(ch, inner) }
                    val rate = rateBytesPerSec
                    if (rate > 0) {
                        windowBytes += n
                        val due = windowStart + windowBytes * 1_000_000_000L / rate
                        val wait = due - now()
                        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    } else {
                        windowStart = now(); windowBytes = 0
                    }
                }
            } catch (e: Exception) {
                if (!socket.isClosed) failure = e
            }
        }, "qa16-head-unit").apply { isDaemon = true; start() }
    }

    private fun onMessage(channel: Int, inner: ByteArray) {
        if (channel != Channel.VIDEO) return
        val m = checkNotNull(Wire.parseData(inner))
        if (m.type != MsgType.VIDEO_DATA || m.data.isEmpty()) return
        val t = now()
        synchronized(this) {
            arrivals += t
            if (AnnexB.isKeyFrame(m.data)) keyArrivals += t
            bytes.write(m.data)
        }
    }

    fun snapshot(): Triple<List<Long>, List<Long>, ByteArray> =
        synchronized(this) { Triple(arrivals.toList(), keyArrivals.toList(), bytes.toByteArray()) }

    fun cmd(type: Int, body: ByteArray? = null) = synchronized(socket) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) socket.getOutputStream().write(part)
        socket.getOutputStream().flush()
    }
}

private class Listener : SessionListener {
    val keyRequests = AtomicInteger()
    @Volatile var stallOnAt = 0L
    @Volatile var stallOffAt = 0L
    @Volatile var videoStart = false
    @Volatile var config: VideoConfig? = null
    @Volatile var connected = false
    override fun onConnected(major: Int, minor: Int) { connected = true }
    override fun onVideoConfig(config: VideoConfig) { this.config = config }
    override fun onVideoStart() { videoStart = true }
    override fun onKeyFrameRequest() { keyRequests.incrementAndGet() }
    override fun onVideoStall(stalled: Boolean) { if (stalled) stallOnAt = now() else stallOffAt = now() }
}

private fun waitFor(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val end = now() + timeoutMs * 1_000_000
    while (!cond()) {
        check(now() < end) { "timeout waiting for $what" }
        Thread.sleep(1)
    }
}

private class Link(fps: Int, writeStallMs: Long = 0) : AutoCloseable {
    private val server = ServerSocket().apply {
        receiveBufferSize = 16 * 1024
        bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1)
    }
    private val phone = Socket().apply {
        sendBufferSize = 16 * 1024
        connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort))
    }
    val hu = HeadUnit(server.accept())
    val transport = StreamTransport.fromSocket(phone)
    val listener = Listener()
    val session = CarLifeSession(
        transport,
        SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = false,
            writeStallMs = writeStallMs),
        listener,
    )

    init {
        session.start()
        hu.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        waitFor("connected") { listener.connected }
        hu.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, fps))
        waitFor("video config") { listener.config != null }
        check(listener.config!!.fps == fps) { "negotiated ${listener.config!!.fps} fps, wanted $fps" }
        hu.cmd(MsgType.VIDEO_ENCODER_START)
        waitFor("video start") { listener.videoStart }
    }

    override fun close() {
        session.close()
        hu.socket.close()
        server.close()
    }
}

/** Accepted frames: send time and whether it was a key frame; refused frames counted separately. */
private class Run(val sendTimes: List<Long>, val refused: Int, val startNs: Long)

/**
 * Emits [count] frames at [fps] on an absolute schedule. Delta frames come from [gop]; after a key frame request the
 * encoder emits key frames from [intra] (same pictures, all IDR) until [gop] reaches its next natural key frame.
 */
private fun produce(l: Link, gop: Stream, intra: Stream?, fps: Int, count: Int, onTick: (Int, Long) -> Unit = { _, _ -> }): Run {
    val period = 1_000_000_000L / fps
    check(l.session.sendVideoFrame(gop.csd))
    val sends = ArrayList<Long>()
    var refused = 0
    var seenRequests = l.listener.keyRequests.get()
    var forceKey = false
    val start = now() + 20_000_000
    for (i in 0 until count) {
        val due = start + i * period
        while (true) {
            val wait = due - now()
            if (wait <= 0) break
            if (wait > 2_000_000) Thread.sleep((wait - 1_000_000) / 1_000_000) else Thread.onSpinWait()
        }
        onTick(i, start)
        val requests = l.listener.keyRequests.get()
        if (requests != seenRequests) { seenRequests = requests; forceKey = intra != null }
        val idx = i % gop.frames.size
        val natural = AnnexB.isKeyFrame(gop.frames[idx])
        if (natural) forceKey = false
        val frame = if (forceKey) intra!!.frames[idx % intra.frames.size] else gop.frames[idx]
        val t = now()
        if (l.session.sendVideoFrame(frame)) sends += t else refused++
    }
    return Run(sends, refused, start)
}

private fun decodeErrors(bytes: ByteArray, work: File, name: String): String {
    val f = File(work, "$name.h264").apply { writeBytes(bytes) }
    val p = ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-i", f.path, "-f", "null", "-").start()
    p.inputStream.readAllBytes()
    val err = p.errorStream.bufferedReader().readText()
    check(p.waitFor(120, TimeUnit.SECONDS))
    return err.trim()
}

private fun stats(arrivals: List<Long>, period: Double): Triple<Double, Double, Double> {
    val fps = (arrivals.size - 1) / ((arrivals.last() - arrivals.first()) / 1e9)
    val jitter = arrivals.zipWithNext { a, b -> Math.abs(ms(b - a) - period) }
    return Triple(fps, pct(jitter, 0.95), pct(jitter, 0.99))
}

fun main(args: Array<String>) {
    val dir = File(args[0])
    val work = File(dir, "out16").apply { mkdirs() }
    val gop = load(File(dir, "base.h264"))
    val intra = load(File(dir, "intra.h264"))
    check(intra.frames.all { AnnexB.isKeyFrame(it) } && intra.frames.size == gop.frames.size)
    println("QA-16 criteria: FPS +/-${(Criteria.FPS_TOLERANCE * 100).toInt()}%, jitter p95 <= ${Criteria.JITTER_P95_MS} ms, p99 <= ${Criteria.JITTER_P99_MS} ms, latency p95 <= ${Criteria.LATENCY_P95_MS} ms; congested latency <= ${Criteria.CONGESTED_LATENCY_MAX_MS} ms; key frame recovery <= ${Criteria.RECOVERY_MS} ms; stall detect <= ${Criteria.STALL_DETECT_MS} ms, resume <= ${Criteria.STALL_RESUME_MS} ms")
    var passed = 0

    // 1. Steady rates, unloaded. 10 s at 30 fps, 4 s at the other supported rates.
    for ((fps, seconds) in listOf(30 to 10, 25 to 4, 24 to 4, 20 to 4, 15 to 4)) {
        Link(fps).use { l ->
            val count = fps * seconds
            val run = produce(l, gop, null, fps, count)
            waitFor("all frames at the head unit") { l.hu.snapshot().first.size >= run.sendTimes.size }
            val (arrivals, _, bytes) = l.hu.snapshot()
            check(run.refused == 0 && arrivals.size == count) { "$fps fps: refused ${run.refused}, received ${arrivals.size}/$count" }
            val period = 1000.0 / fps
            val (got, p95, p99) = stats(arrivals, period)
            val latency = arrivals.indices.map { ms(arrivals[it] - run.sendTimes[it]) }
            val lat95 = pct(latency, 0.95)
            println("QA-16 $fps fps: $count/$count delivered, %.2f fps, jitter p95 %.2f ms p99 %.2f ms, latency p95 %.2f ms max %.2f ms"
                .format(got, p95, p99, lat95, latency.max()))
            check(Math.abs(got - fps) <= fps * Criteria.FPS_TOLERANCE) { "delivered fps $got" }
            check(p95 <= Criteria.JITTER_P95_MS && p99 <= Criteria.JITTER_P99_MS) { "jitter" }
            check(lat95 <= Criteria.LATENCY_P95_MS) { "latency" }
            check(decodeErrors(bytes, work, "steady$fps").isEmpty()) { "decode errors" }
            check(l.session.stats().framesDropped == 0L)
            passed++
        }
    }

    // 2. Slow head unit for 3 s (150 KB/s, a fifth of the stream rate), then full speed again.
    Link(30).use { l ->
        val slowFrom = 90
        val slowTo = 180
        var slowEndNs = 0L
        val run = produce(l, gop, intra, 30, 300) { i, _ ->
            if (i == slowFrom) l.hu.rateBytesPerSec = 150_000
            if (i == slowTo) { l.hu.rateBytesPerSec = 0; slowEndNs = now() }
        }
        waitFor("all accepted frames at the head unit", 10_000) { l.hu.snapshot().first.size >= run.sendTimes.size }
        val (arrivals, keys, bytes) = l.hu.snapshot()
        check(arrivals.size == run.sendTimes.size) { "accepted ${run.sendTimes.size}, received ${arrivals.size}" }
        val latency = arrivals.indices.map { ms(arrivals[it] - run.sendTimes[it]) }
        val stats = l.session.stats()
        val recovery = ms(keys.first { it > slowEndNs } - slowEndNs)
        val tail = arrivals.filter { it > arrivals.last() - 2_000_000_000L }
        val (tailFps, _, _) = stats(tail, 1000.0 / 30)
        val errors = decodeErrors(bytes, work, "congested")
        println("QA-16 slow head unit: ${run.sendTimes.size} sent, ${run.refused} refused, ${stats.overflows} overflows, ${l.listener.keyRequests.get()} key frame requests, max latency %.0f ms, key frame %.0f ms after full speed, last 2 s %.2f fps, decoder errors: ${errors.ifEmpty { "none" }}"
            .format(latency.max(), recovery, tailFps))
        check(run.refused > 0 && stats.overflows > 0) { "the slow reader did not cause back-pressure" }
        check(latency.max() <= Criteria.CONGESTED_LATENCY_MAX_MS) { "backlog not bounded" }
        check(recovery <= Criteria.RECOVERY_MS) { "slow key frame recovery" }
        check(Math.abs(tailFps - 30) <= 30 * Criteria.FPS_TOLERANCE) { "rate not restored" }
        check(errors.isEmpty()) { "a refused frame broke the decodable stream" }
        passed++
    }

    // 3. Head unit stops reading for 3 s: stall reported, then resumed with a key frame.
    Link(30, writeStallMs = 1_000).use { l ->
        var stopNs = 0L
        var resumeNs = 0L
        val run = produce(l, gop, intra, 30, 300) { i, _ ->
            if (i == 90) { l.hu.stopped = true; stopNs = now() }
            if (i == 180) { l.hu.stopped = false; resumeNs = now() }
        }
        waitFor("all accepted frames at the head unit", 10_000) { l.hu.snapshot().first.size >= run.sendTimes.size }
        val (arrivals, keys, bytes) = l.hu.snapshot()
        check(arrivals.size == run.sendTimes.size)
        val detect = ms(l.listener.stallOnAt - stopNs)
        val resume = ms(l.listener.stallOffAt - resumeNs)
        val recovery = ms(keys.first { it > resumeNs } - resumeNs)
        val errors = decodeErrors(bytes, work, "stall")
        println("QA-16 stopped head unit: stall reported after %.0f ms, cleared %.0f ms after reading resumed, key frame after %.0f ms, ${run.refused} frames refused, decoder errors: ${errors.ifEmpty { "none" }}"
            .format(detect, resume, recovery))
        check(l.listener.stallOnAt in stopNs..resumeNs && detect <= Criteria.STALL_DETECT_MS) { "stall not reported" }
        check(l.listener.stallOffAt >= resumeNs && resume <= Criteria.STALL_RESUME_MS) { "stall not cleared" }
        check(recovery <= Criteria.RECOVERY_MS) { "slow key frame recovery" }
        check(errors.isEmpty())
        check(l.session.stats().writeStalls == 1)
        passed++
    }

    check(passed == 7)
    println("QA-16 PASS: $passed/7 pacing cases (5 steady rates, slow reader, stopped reader)")
    println("QA-16 LIMITATION: loopback TCP with 16 KiB socket buffers on a shared CI runner; USB AOA timing, phone encoders under thermal load and head unit decoders are not covered. 60 fps requests are negotiated down to 30 (QA-14), so 60 fps is not a supported target.")
}
