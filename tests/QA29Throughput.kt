import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import carlife.phone.transport.Transport
import carlife.phone.transport.TransportKind
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

/*
 * QA-29 throughput benchmark. In-memory and loopback are measured separately, each for 3 s per case, twice:
 *  - in-memory: CarLifeSession over a transport that only counts what it is given (session, framing and copy cost);
 *  - loopback: CarLifeSession over StreamTransport on one TCP socket to a head unit that reads with FrameParser;
 *  - reference: the same outer-framed bytes with the same write boundaries (header, then 16 KiB pieces) written
 *    straight to the same kind of socket by one thread, no library; a raw 2-write socket is printed for information.
 * Cases: video frames of 4 KB, 32 KB and 128 KB, and 10 ms PCM audio packets (1,920 B). Reported: bytes/s, frames/s,
 * process CPU (share of one core) and RSS. Criteria: every frame the session accepted arrives (counted by the head
 * unit), loopback video reaches >= 25 % of the equivalent reference and >= 100x an 8 Mbit/s stream for 32 KB and 128 KB frames, in-memory video and audio run
 * at >= 20x what a 30 fps 1080p stream (8 Mbit/s) and 48 kHz stereo PCM need, and the two runs agree within 2x.
 */

private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
private fun rssKb(): Long = runCatching { File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong() }.getOrDefault(-1)
private val CSD = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
private fun idr(size: Int) = ByteArray(size).also { it[3] = 1; it[4] = 0x65; it[5] = 0x88.toByte() }
private const val SECONDS = 3.0

private class Result(val name: String, val bytes: Long, val frames: Long, val secs: Double, val cpu: Double, val rss: Long) {
    val bps get() = bytes / secs
    val fps get() = frames / secs
    override fun toString() = "%-26s %9.1f MB/s %9.0f /s  CPU %4.0f%%  RSS %d MB".format(name, bps / 1e6, fps, cpu * 100, rss / 1024)
}

/** Counts what the session hands to the link; nothing is queued. */
private class CountingTransport : Transport {
    override val kind = TransportKind.USB_AOA
    override val label = "count"
    val bytes = AtomicLong()
    val messages = AtomicLong()
    private var sink: ((Int, ByteArray) -> Unit)? = null
    override fun start(sink: (Int, ByteArray) -> Unit, onWritten: (Int, ByteArray) -> Unit, onClosed: (String) -> Unit) { this.sink = sink }
    override fun send(channel: Int, inner: ByteArray) { bytes.addAndGet(inner.size + 8L); messages.incrementAndGet() }
    override fun close() = Unit
    override val rxBytes = 0L
    override fun queueSize(channel: Int) = 0
    override val queuedVideoBytes = 0L
    override val queuedVideoFrames = 0
    fun cmd(type: Int, body: ByteArray? = null) = sink!!(Channel.CMD, Wire.cmdInner(type, body))
}

private val CONFIG = SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = false, videoKeepalive = false)

private fun measure(name: String, body: (deadline: Long) -> Pair<Long, Long>): Result {
    val cpu0 = os.processCpuTime
    val t0 = System.nanoTime()
    val (bytes, frames) = body(t0 + (SECONDS * 1e9).toLong())
    val secs = (System.nanoTime() - t0) / 1e9
    return Result(name, bytes, frames, secs, (os.processCpuTime - cpu0) / 1e9 / secs, rssKb())
}

private fun inMemoryVideo(size: Int): Result {
    val t = CountingTransport()
    val s = CarLifeSession(t, CONFIG, object : SessionListener {})
    s.start()
    t.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
    t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
    t.cmd(MsgType.VIDEO_ENCODER_START)
    s.setCodecConfig(CSD)
    val f = idr(size)
    val b0 = t.bytes.get()
    val r = measure("in-memory video ${size / 1024} KB") { end ->
        var n = 0L
        while (System.nanoTime() < end) repeat(64) { if (s.sendVideoFrame(f, true)) n++ }
        (t.bytes.get() - b0) to n
    }
    s.close()
    return r
}

private fun inMemoryAudio(): Result {
    val t = CountingTransport()
    val s = CarLifeSession(t, CONFIG, object : SessionListener {})
    s.start()
    t.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
    check(s.audioInit(AudioStream.MEDIA, 48_000, 2))
    val p = ByteArray(1920)
    val b0 = t.bytes.get()
    val r = measure("in-memory audio 10 ms") { end ->
        var n = 0L
        while (System.nanoTime() < end) repeat(64) { if (s.audioData(AudioStream.MEDIA, p)) n++ }
        (t.bytes.get() - b0) to n
    }
    s.close()
    return r
}

/** A head unit on loopback that reads everything with FrameParser and counts VIDEO_DATA and MEDIA_DATA. */
private class Sink(val socket: Socket) {
    val video = AtomicLong()
    val media = AtomicLong()
    val bytes = AtomicLong()
    init {
        Thread({
            val parser = FrameParser()
            val b = ByteArray(256 * 1024)
            runCatching {
                while (true) {
                    val n = socket.getInputStream().read(b)
                    if (n < 0) break
                    bytes.addAndGet(n.toLong())
                    parser.feed(b, 0, n) { ch, inner ->
                        when (Wire.typeOf(ch, inner)) {
                            MsgType.VIDEO_DATA -> if (inner.size > 12) video.incrementAndGet()
                            MsgType.MEDIA_DATA -> media.incrementAndGet()
                        }
                    }
                }
            }
        }, "qa29-sink").apply { isDaemon = true; start() }
    }
}

private fun pair(): Pair<Socket, Socket> {
    val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1) }
    val phone = Socket(InetAddress.getLoopbackAddress(), server.localPort)
    val hu = server.accept()
    server.close()
    return phone to hu
}

private fun loopback(size: Int?): Result {
    val (phone, hu) = pair()
    val sink = Sink(hu)
    val s = CarLifeSession(StreamTransport.fromSocket(phone), CONFIG, object : SessionListener {})
    s.start()
    fun cmd(type: Int, body: ByteArray? = null) { for (p in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) hu.getOutputStream().write(p) }
    cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
    Thread.sleep(200)
    val r: Result
    if (size != null) {
        cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        cmd(MsgType.VIDEO_ENCODER_START)
        Thread.sleep(200)
        s.setCodecConfig(CSD)
        val f = idr(size)
        val v0 = sink.video.get()
        var accepted = 0L
        val b0 = sink.bytes.get()
        r = measure("loopback video ${size / 1024} KB") { end ->
            while (System.nanoTime() < end) { if (s.sendVideoFrame(f, true)) accepted++ else Thread.onSpinWait() }
            val drained = System.nanoTime() + 5_000_000_000L
            while (sink.video.get() - v0 < accepted && System.nanoTime() < drained) Thread.sleep(1)
            (sink.bytes.get() - b0) to (sink.video.get() - v0)
        }
        check(sink.video.get() - v0 == accepted) { "${accepted - (sink.video.get() - v0)} accepted frames did not arrive" }
    } else {
        check(s.audioInit(AudioStream.MEDIA, 48_000, 2))
        val p = ByteArray(1920)
        Thread.sleep(100)
        val m0 = sink.media.get()
        var accepted = 0L
        val b0 = sink.bytes.get()
        r = measure("loopback audio 10 ms") { end ->
            while (System.nanoTime() < end) { if (s.audioData(AudioStream.MEDIA, p)) accepted++ else Thread.onSpinWait() }
            val drained = System.nanoTime() + 5_000_000_000L
            while (sink.media.get() - m0 < accepted && System.nanoTime() < drained) Thread.sleep(1)
            (sink.bytes.get() - b0) to (sink.media.get() - m0)
        }
        check(sink.media.get() - m0 == accepted) { "${accepted - (sink.media.get() - m0)} accepted audio packets did not arrive" }
    }
    s.close(); runCatching { hu.close() }
    return r
}

/**
 * The same outer-framed VIDEO_DATA bytes written by one thread to the same kind of socket, without the library.
 * [chunked]: with the library's write boundaries (the outer header, then the inner message in 16 KiB pieces, as
 * Wire.writeSequence and the original CarLife writer do; USB accessory links depend on them): the equivalent
 * reference. Otherwise one write per message: shows what those boundaries cost on this machine (information only).
 */
private fun reference(size: Int, chunked: Boolean): Result {
    val (phone, hu) = pair()
    val sink = Sink(hu)
    val inner = Wire.dataInner(MsgType.VIDEO_DATA, 0, CSD + idr(size))
    val parts = if (chunked) Wire.writeSequence(Channel.VIDEO, inner) else listOf(Wire.outerHeader(Channel.VIDEO, inner.size), inner)
    val out = phone.getOutputStream()
    val b0 = sink.bytes.get()
    val r = measure("${if (chunked) "reference" else "raw 2-write"} socket ${size / 1024} KB") { end ->
        var n = 0L
        while (System.nanoTime() < end) { for (part in parts) out.write(part); n++ }
        out.flush()
        val drained = System.nanoTime() + 5_000_000_000L
        while (sink.video.get() < n && System.nanoTime() < drained) Thread.sleep(1)
        (sink.bytes.get() - b0) to sink.video.get()
    }
    phone.close(); hu.close()
    return r
}

private fun oneRun(): Map<String, Result> {
    val all = ArrayList<Result>()
    for (size in listOf(4 * 1024, 32 * 1024, 128 * 1024)) all += inMemoryVideo(size)
    all += inMemoryAudio()
    for (size in listOf(4 * 1024, 32 * 1024, 128 * 1024)) { all += loopback(size); all += reference(size, true); all += reference(size, false) }
    all += loopback(null)
    return all.associateBy { it.name }
}

fun main() {
    val rt = ManagementFactory.getRuntimeMXBean()
    println("QA-29 runner: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, ${Runtime.getRuntime().availableProcessors()} CPUs, ${rt.vmName} ${rt.vmVersion}; " +
        "${SECONDS.toInt()} s per case; loopback is one TCP socket, no encryption")
    oneRun() // warm-up
    val runs = (1..2).map { r -> oneRun().also { m -> println("QA-29 run $r:"); m.values.forEach { println("  $it") } } }
    val failures = ArrayList<String>()
    for ((i, m) in runs.withIndex()) {
        for (kb in listOf(32, 128)) {
            val lib = m.getValue("loopback video $kb KB").bps
            val ref = m.getValue("reference socket $kb KB").bps
            println("QA-29 run ${i + 1} loopback ${kb} KB frames: %.0f %% of the reference socket".format(100 * lib / ref))
            if (lib < 0.25 * ref) failures += "run ${i + 1}: $kb KB video at ${(100 * lib / ref).toInt()} % of the reference"
            if (lib < 100 * 8e6 / 8) failures += "run ${i + 1}: $kb KB loopback video below 100x 8 Mbit/s"
        }
        val need1080 = 8e6 / 8 * 20
        for (kb in listOf(4, 32, 128)) if (m.getValue("in-memory video $kb KB").bps < need1080) failures += "in-memory $kb KB below 20x 8 Mbit/s"
        if (m.getValue("in-memory audio 10 ms").bps < 48_000 * 4 * 20) failures += "in-memory audio below 20x real time"
        if (m.getValue("loopback audio 10 ms").bps < 48_000 * 4 * 20) failures += "loopback audio below 20x real time"
    }
    for (name in runs[0].keys) {
        val a = runs[0].getValue(name).bps
        val b = runs[1].getValue(name).bps
        if (a > 2 * b || b > 2 * a) failures += "$name differs between runs (%.1f vs %.1f MB/s)".format(a / 1e6, b / 1e6)
    }
    check(failures.isEmpty()) { failures.joinToString("; ") }
    println("QA-29 PASS: every accepted frame and packet arrived; loopback video >= 25 % of the equivalent reference socket and >= 100x 8 Mbit/s for 32 and 128 KB; " +
        "in-memory and audio >= 20x real time; runs agree within 2x")
    println("QA-29 LIMITATION: one machine, loopback TCP; no USB or Wi-Fi link, no encryption, synthetic frames; the six-socket " +
        "wireless transport is not measured; CPU is the whole JVM process (head unit side included on loopback)")
}
