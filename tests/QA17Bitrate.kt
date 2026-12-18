import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import carlife.phone.transport.TransportKind
import carlife.phone.video.AnnexB
import carlife.phone.video.VideoSizePolicy
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/*
 * QA-17 bitrate control.
 *  A. Negotiated bitrate: width tiers x head unit profiles against an independent table of Baidu tiers and ceilings.
 *  B. Key-frame-driven ceilings (Mobis CCNC up/down, Honda XR-V one-way cut, Honda hard limit) against an oracle.
 *  C. Real libx264 encodes at each negotiated bitrate through a loopback StreamTransport: delivered bitrate and wire
 *     overhead.
 *  D. Constrained bandwidth with adaptive bitrate off: the link drops to half the stream rate and recovers; goodput,
 *     backlog, recovery, no bitrate change.
 *  E. The same link with adaptive bitrate on and an encoder ladder that follows onLinkBitrate: reaction, smooth
 *     picture once adapted, restore to the negotiated bitrate.
 */

private object Criteria {
    const val DELIVERED_TOLERANCE = 0.10  // delivered video bitrate within ±10 % of the negotiated bitrate
    const val HEADER_BYTES_PER_MESSAGE = 20 // protocol minimum: 8-byte outer + 12-byte inner header, nothing else
    const val GOODPUT_MIN = 0.85          // video payload per byte the constrained link could carry
    const val BACKLOG_MAX_MS = 1_500.0    // same bound as QA-16
    const val RECOVERY_MS = 1_600.0
    const val ADAPT_REACTION_MS = 1_500.0 // slow link -> first lower link bitrate
    // slow link -> last change while it stays slow. Two cuts a second apart, each followed at the next key frame
    // (GOP 1 s) and seen as congestion only once 500 ms have queued: 2.2 s locally, 4.1 s on a CI runner. The slow
    // link lasts 10 s, so the last 3 s start at least 1 s (one GOP) after the latest allowed settle.
    const val ADAPT_SETTLE_MS = 6_000.0
    // Once adapted, every frame is accepted and none waits longer than the engine's own queue bound (500 ms).
    const val ADAPT_STEADY_LATENCY_MS = 500.0
    // Link back to full speed -> negotiated bitrate again. Above the rate of the last cut the session
    // waits 10 s after the last congestion before probing (no sawtooth on a link that really is slow), then steps
    // x1.25 every 3 s: about 14 s from a half-rate link.
    const val ADAPT_RESTORE_MS = 20_000.0
}

// ---------------- independent oracle ----------------

private fun tier(width: Int) = when {
    width <= 768 -> 1_150_000
    width <= 848 -> 1_280_000
    width <= 1024 -> 1_920_000
    width <= 1280 -> 2_560_000
    else -> 3_840_000
}

private class HuCase(val name: String, val ceiling: Int?, val info: ByteArray?, val channel: String?)

private val units = listOf(
    HuCase("generic", null, null, "12345678"),
    HuCase("Mazda 20622111", 1_500_000, null, "20622111"),
    HuCase("Bon-Auto 20362105", 1_000_000, null, "20362105"),
    HuCase("VW ID", 2_000_000, HuMsgs.huInfo(manufacturer = "VW BT 0001"), "20082138"),
    HuCase("Mobis CCNC", 3_840_000, HuMsgs.huInfo(board = "CCNC"), "20022188"),
    HuCase("Honda XR-V", 6_000_000, null, "20772122"),
    HuCase("Pioneer RM56E8B", 800_000, HuMsgs.huInfo(manufacturer = "Pioneer", model = "RM56E8B"), "12345678"),
)

// ---------------- in-process session ----------------

private class Bench(u: HuCase, width: Int = 1280, height: Int = 720) : AutoCloseable {
    val now = AtomicLong(1_000_000)
    val t = FakeTransport(TransportKind.USB_AOA)
    val l = RecordingListener()
    val s = CarLifeSession(t, SessionConfig(DeviceInfo(), videoSize = VideoSizePolicy.AS_REQUESTED,
        contentEncryption = false, startFallback = false, fixSps = false), l, clock = { now.get() })

    init {
        s.start()
        t.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0")
        u.info?.let { t.cmd(MsgType.HU_INFO, it) }
        u.channel?.let { t.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic(it)); l.await("identified") }
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(width, height, 30))
        l.await("video config")
        t.cmd(MsgType.VIDEO_ENCODER_START)
        l.await("video start")
        s.setCodecConfig(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x80.toByte(), 0x1F, 0xAB.toByte(), 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()))
    }

    fun key(size: Int) = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(size - 5) { 7 }
    fun delta(size: Int = 10_000) = byteArrayOf(0, 0, 0, 1, 0x41) + ByteArray(size - 5) { 3 }

    override fun close() = s.close("test end")
}

private fun partA(): Int {
    var n = 0
    for (u in units) for (w in listOf(768, 848, 1024, 1280, 1920)) Bench(u, w, 720).use { b ->
        val cfg = checkNotNull(b.l.videoConfig)
        val want = minOf(tier(w), u.ceiling ?: Int.MAX_VALUE)
        check(cfg.width == w) { "${u.name}: width ${cfg.width}" }
        check(cfg.bitrate == want) { "${u.name} $w: negotiated ${cfg.bitrate}, expected $want" }
        check(cfg.maxBitrate == u.ceiling) { "${u.name}: ceiling ${cfg.maxBitrate}" }
        val announced = b.l.ceilings.toList()
        check(announced == listOfNotNull(u.ceiling)) { "${u.name}: announced $announced" }
        n++
    }
    println("QA-17 A: $n/35 negotiated bitrates match the Baidu width tiers capped by the head unit ceiling")
    return n
}

private fun partB(): Int {
    var cases = 0
    // Mobis CCNC: > 300 KB lowers by 0.7 (floor 1 Mbit/s); 5 key frames < 150 KB in a row raise by 1.15 (cap 3.84).
    Bench(units.first { it.name == "Mobis CCNC" }).use { b ->
        var oracle = 3_840_000
        var calm = 0
        val expected = ArrayList<Int>()
        val sizes = listOf(400_000, 400_000, 400_000, 400_000, 400_000) + List(5) { 100_000 } + listOf(200_000) +
            List(4) { 100_000 } + listOf(350_000) + List(20) { 100_000 } + List(45) { 120_000 }
        for (size in sizes) {
            b.now.addAndGet(1_000)
            check(b.s.sendVideoFrame(b.key(size))) { "Mobis key frame $size refused" }
            if (size > 300 * 1024) {
                calm = 0
                val next = maxOf(1_000_000, Math.round(oracle * 0.7).toInt())
                if (next < oracle) { oracle = next; expected += next }
            } else if (size >= 150 * 1024) calm = 0
            else if (++calm >= 5) {
                calm = 0
                if (oracle < 3_840_000) {
                    oracle = minOf(3_840_000, maxOf(oracle + 1, Math.round(oracle * 1.15).toInt()))
                    expected += oracle
                }
            }
        }
        val got = b.l.ceilings.drop(1)
        check(got == expected) { "Mobis ceilings $got, oracle $expected" }
        check(got.last() == 3_840_000 && got.min() == 1_000_000)
        cases++
        println("QA-17 B Mobis CCNC: ${got.size} ceiling changes match the oracle (down to ${got.min()}, back to ${got.last()})")
    }
    // Honda XR-V: > 450 KB cuts the ceiling to 0.75 x min(ceiling, current), floor 1.5 Mbit/s, at most once per second,
    // never up again. Key frames above 580 KB are not sent; P frames wait for a key frame that fits.
    Bench(units.first { it.name == "Honda XR-V" }).use { b ->
        var oracle = 6_000_000
        val expected = ArrayList<Int>()
        var last = Long.MIN_VALUE
        for ((i, size) in listOf(500_000, 500_000, 500_000, 500_000, 500_000, 500_000, 500_000, 100_000).withIndex()) {
            b.now.addAndGet(if (i == 1) 400 else 1_000) // the second key frame comes too soon for another cut
            check(b.s.sendVideoFrame(b.key(size)))
            if (size > 450_000 && (last == Long.MIN_VALUE || b.now.get() - last >= 1_000)) {
                val next = maxOf(1_500_000, (oracle * 0.75).toInt())
                if (next < oracle) { oracle = next; expected += next; last = b.now.get() }
            }
        }
        val got = b.l.ceilings.drop(1)
        check(got == expected) { "Honda ceilings $got, oracle $expected" }
        check(got.last() == 1_500_000)
        val requests = b.l.count("key frame")
        b.now.addAndGet(2_000)
        check(!b.s.sendVideoFrame(b.key(600_000))) { "an oversized key frame was sent" }
        check(!b.s.sendVideoFrame(b.delta())) { "a P frame after a dropped key frame was sent" }
        check(b.l.count("key frame") == requests + 1) { "no key frame request after the oversized key frame" }
        check(b.s.sendVideoFrame(b.key(500_000)) && b.s.sendVideoFrame(b.delta()))
        cases += 2
        println("QA-17 B Honda XR-V: ${got.size} one-way cuts match the oracle (6.0 -> ${got.last() / 1000} kbit/s, none within 1 s); 600 KB key frame withheld, key frame requested, P frames held until a 500 KB key frame")
    }
    return cases
}

// ---------------- real transport ----------------

private class Stream(val csd: ByteArray, val frames: List<ByteArray>)

private fun load(file: File): Stream {
    val d = file.readBytes()
    val starts = ArrayList<Int>()
    var i = 0
    while (i + 2 < d.size) {
        if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
            starts += if (i > 0 && d[i - 1].toInt() == 0 && (starts.isEmpty() || starts.last() < i - 1)) i - 1 else i
            i += 3
        } else i++
    }
    val nals = starts.indices.map { d.copyOfRange(starts[it], if (it + 1 < starts.size) starts[it + 1] else d.size) }
    fun type(n: ByteArray) = n[if (n[2].toInt() == 1) 3 else 4].toInt() and 0x1F
    fun firstMb(n: ByteArray) = n[(if (n[2].toInt() == 1) 3 else 4) + 1].toInt() and 0x80 != 0
    val csd = ByteArrayOutputStream()
    val frames = ArrayList<ByteArray>()
    var cur = ByteArrayOutputStream()
    var vcl = false
    for (n in nals) {
        val t = type(n)
        if (vcl && (t in listOf(6, 7, 8, 9) || (t in 1..5 && firstMb(n)))) {
            frames += cur.toByteArray(); cur = ByteArrayOutputStream(); vcl = false
        }
        if (t == 7 || t == 8) { if (frames.isEmpty()) csd.write(n); continue }
        cur.write(n)
        if (t in 1..5) vcl = true
    }
    if (vcl) frames += cur.toByteArray()
    return Stream(csd.toByteArray(), frames)
}

private fun now() = System.nanoTime()

private class HeadUnit(val socket: Socket) {
    val wire = AtomicLong()
    val messages = AtomicLong()
    val payload = AtomicLong()
    val arrivals = ArrayList<Pair<Long, Int>>() // time, payload bytes
    val keys = ArrayList<Long>()
    private val bytes = ByteArrayOutputStream()
    @Volatile var rate = 0L
    private val parser = FrameParser()

    init {
        Thread({
            val buf = ByteArray(4096)
            var start = now()
            var count = 0L
            try {
                while (true) {
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    parser.feed(buf, 0, n) { ch, inner ->
                        if (ch != Channel.VIDEO) return@feed
                        wire.addAndGet(8L + inner.size)
                        messages.incrementAndGet()
                        val m = checkNotNull(Wire.parseData(inner))
                        if (m.type != MsgType.VIDEO_DATA || m.data.isEmpty()) return@feed
                        payload.addAndGet(m.data.size.toLong())
                        synchronized(this) {
                            arrivals += now() to m.data.size
                            if (AnnexB.isKeyFrame(m.data)) keys += now()
                            bytes.write(m.data)
                        }
                    }
                    val r = rate
                    if (r > 0) {
                        count += n
                        val wait = start + count * 1_000_000_000L / r - now()
                        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    } else { start = now(); count = 0 }
                }
            } catch (_: Exception) {
            }
        }, "qa17-head-unit").apply { isDaemon = true; start() }
    }

    fun received() = synchronized(this) { bytes.toByteArray() }
    fun snapshot() = synchronized(this) { arrivals.toList() to keys.toList() }

    fun cmd(type: Int, body: ByteArray? = null) = synchronized(socket) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) socket.getOutputStream().write(part)
        socket.getOutputStream().flush()
    }
}

private class Link(width: Int, height: Int, adaptive: Boolean = true) : AutoCloseable {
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
    val l = RecordingListener()
    val s = CarLifeSession(transport, SessionConfig(DeviceInfo(), videoSize = VideoSizePolicy.AS_REQUESTED,
        contentEncryption = false, startFallback = false, fixSps = false, adaptiveBitrate = adaptive), l)

    /** Link bitrate changes with their times. */
    fun links(): List<Pair<Long, Int>> = synchronized(linkLog) { linkLog.toList() }
    private val linkLog = ArrayList<Pair<Long, Int>>()

    init {
        s.start()
        hu.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0")
        hu.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic("12345678"))
        l.await("identified")
        hu.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(width, height, 30))
        l.await("video config")
        hu.cmd(MsgType.VIDEO_ENCODER_START)
        l.await("video start")
    }

    /** Sends [count] frames at 30 fps on an absolute schedule; returns the send times of the accepted frames. */
    fun produce(st: Stream, count: Int, onTick: (Int) -> Unit = {}): Pair<List<Long>, Int> =
        produce(mapOf(Int.MAX_VALUE to st), count, onTick).let { it.first to it.second }

    /**
     * Like an encoder that follows [SessionListener.onLinkBitrate]: at each key frame position it switches to the
     * highest encode in [ladder] (bitrate -> stream, same pictures, aligned key frames) that fits the link bitrate.
     * Returns accepted send times, refused count and the refused frame times.
     */
    fun produce(ladder: Map<Int, Stream>, count: Int, onTick: (Int) -> Unit): Triple<List<Long>, Int, List<Long>> {
        val rungs = ladder.toSortedMap()
        var bitrate = Int.MAX_VALUE
        var st = rungs.values.last()
        check(s.sendVideoFrame(st.csd))
        val sends = ArrayList<Long>()
        val refusedAt = ArrayList<Long>()
        var refused = 0
        var seen = 0
        val start = now() + 20_000_000
        for (i in 0 until count) {
            val due = start + i * 33_333_333L
            while (due - now() > 0) {
                val w = due - now()
                if (w > 2_000_000) Thread.sleep((w - 1_000_000) / 1_000_000) else Thread.onSpinWait()
            }
            onTick(i)
            val events = l.events.toList().filter { it.startsWith("link ") }
            for (e in events.drop(seen)) {
                bitrate = e.removePrefix("link ").toInt()
                synchronized(linkLog) { linkLog += now() to bitrate }
            }
            seen = events.size
            val idx = i % st.frames.size
            if (AnnexB.isKeyFrame(st.frames[idx])) {
                val next = rungs.entries.lastOrNull { it.key <= bitrate }?.value ?: rungs.values.first()
                if (next !== st) { st = next; check(s.sendVideoFrame(st.csd)) }
            }
            val t = now()
            if (s.sendVideoFrame(st.frames[idx])) sends += t else { refused++; refusedAt += t }
        }
        return Triple(sends, refused, refusedAt)
    }

    override fun close() {
        s.close()
        hu.socket.close()
        server.close()
    }
}

private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
    val end = now() + timeoutMs * 1_000_000
    while (!cond()) {
        check(now() < end) { "timeout waiting for $what" }
        Thread.sleep(2)
    }
}

private fun decodeErrors(bytes: ByteArray, work: File, name: String): String {
    val f = File(work, "$name.h264").apply { writeBytes(bytes) }
    val p = ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-i", f.path, "-f", "null", "-").start()
    p.inputStream.readAllBytes()
    val err = p.errorStream.bufferedReader().readText()
    check(p.waitFor(120, TimeUnit.SECONDS))
    return err.trim()
}

private fun partC(dir: File, work: File): Int {
    var n = 0
    for ((w, h) in listOf(768 to 432, 1024 to 576, 1280 to 720, 1920 to 720)) Link(w, h).use { link ->
        val target = checkNotNull(link.l.videoConfig).bitrate
        check(target == tier(w))
        val st = load(File(dir, "tier$target.h264"))
        val (sends, refused) = link.produce(st, st.frames.size)
        val expected = st.csd.size + st.frames.sumOf { it.size }.toLong()
        waitFor("all bytes") { link.hu.payload.get() >= expected }
        check(refused == 0 && sends.size == st.frames.size)
        check(link.hu.received().contentEquals(st.csd + st.frames.fold(ByteArray(0)) { a, f -> a + f }))
        val seconds = st.frames.size / 30.0
        val delivered = link.hu.payload.get() * 8 / seconds
        val headers = link.hu.wire.get() - link.hu.payload.get()
        val overhead = headers.toDouble() / link.hu.payload.get()
        println("QA-17 C ${w}x$h: negotiated ${target / 1000} kbit/s, delivered %.0f kbit/s (%+.1f%%), ${st.frames.size}/${st.frames.size} frames, header bytes %.1f per VIDEO message (%.2f%% of payload)"
            .format(delivered / 1000, 100 * (delivered - target) / target, headers.toDouble() / link.hu.messages.get(), overhead * 100))
        check(Math.abs(delivered - target) <= target * Criteria.DELIVERED_TOLERANCE) { "delivered bitrate" }
        check(headers == Criteria.HEADER_BYTES_PER_MESSAGE * link.hu.messages.get()) { "bytes beyond the protocol headers" }
        check(decodeErrors(link.hu.received(), work, "tier$target").isEmpty())
        n++
    }
    return n
}

private fun partD(dir: File, work: File): Int {
    Link(1280, 720, adaptive = false).use { link ->
        val target = checkNotNull(link.l.videoConfig).bitrate
        val st = load(File(dir, "tier$target.h264"))
        val linkRate = target / 8L / 2 // half the stream rate, bytes per second
        var slowStart = 0L
        var slowEnd = 0L
        val ceilingsBefore = link.l.ceilings.size
        val (sends, refused) = link.produce(st, 300) { i ->
            if (i == 90) { link.hu.rate = linkRate; slowStart = now() }
            if (i == 210) { link.hu.rate = 0; slowEnd = now() }
        }
        waitFor("all accepted frames") { link.hu.snapshot().first.size >= sends.size }
        val (arrivals, keys) = link.hu.snapshot()
        check(arrivals.size == sends.size)
        val latency = arrivals.indices.map { (arrivals[it].first - sends[it]) / 1e6 }
        val settled = slowStart + 1_000_000_000L
        val inSlow = arrivals.filter { it.first in settled..slowEnd }.sumOf { it.second.toLong() }
        val goodput = inSlow / ((slowEnd - settled) / 1e9) / linkRate
        val recovery = (keys.first { it > slowEnd } - slowEnd) / 1e6
        val tail = arrivals.filter { it.first > arrivals.last().first - 2_000_000_000L }
        val tailFps = (tail.size - 1) / ((tail.last().first - tail.first().first) / 1e9)
        val adaptive = link.l.ceilings.size - ceilingsBefore
        val errors = decodeErrors(link.hu.received(), work, "constrained")
        println("QA-17 D adaptive off, link at ${linkRate * 8 / 1000} kbit/s (half of ${target / 1000}): ${sends.size} sent, $refused refused, goodput %.0f%% of the link, max latency %.0f ms, key frame %.0f ms after the link recovered, last 2 s %.2f fps, bitrate changes requested: $adaptive, decoder errors: ${errors.ifEmpty { "none" }}"
            .format(goodput * 100, latency.max(), recovery, tailFps))
        check(refused > 0) { "no back-pressure" }
        check(goodput >= Criteria.GOODPUT_MIN) { "goodput" }
        check(latency.max() <= Criteria.BACKLOG_MAX_MS) { "backlog" }
        check(recovery <= Criteria.RECOVERY_MS) { "recovery" }
        check(Math.abs(tailFps - 30) <= 0.6) { "rate not restored" }
        check(errors.isEmpty())
        check(adaptive == 0)
    }
    return 1
}

/** Bandwidth-adaptive bitrate (CLP-IMP-03): the same half-rate link, an encoder that follows onLinkBitrate. */
private fun partE(dir: File, work: File): Int {
    Link(1280, 720).use { link ->
        val negotiated = checkNotNull(link.l.videoConfig).bitrate
        val ladder = listOf(2_560_000, 2_240_000, 1_800_000, 1_500_000, 1_200_000, 1_000_000, 800_000, 600_000).associateWith { load(File(dir, "ladder$it.h264")) }
        val linkRate = negotiated / 8L / 2
        var slowStart = 0L
        var slowEnd = 0L
        val (sends, refused, refusedAt) = link.produce(ladder, 1_080) { i ->
            if (i == 90) { link.hu.rate = linkRate; slowStart = now() }
            if (i == 390) { link.hu.rate = 0; slowEnd = now() }
        }
        waitFor("all accepted frames") { link.hu.snapshot().first.size >= sends.size }
        val (arrivals, _) = link.hu.snapshot()
        val links = link.links()
        val firstCut = links.firstOrNull { it.first > slowStart }
        check(firstCut != null) { "no link bitrate change on a half-rate link" }
        val reaction = (firstCut.first - slowStart) / 1e6
        val steadyFrom = slowEnd - 3_000_000_000L
        val steadyRefused = refusedAt.count { it in steadyFrom..slowEnd }
        // Every frame the encoder produced in the window reached the head unit, so the rate is that of the accepted
        // frames; the delay they saw on the way (socket buffers on a link at its limit) is checked as latency.
        val steady = sends.indices.filter { sends[it] in steadyFrom..slowEnd }
        val steadyFps = (steady.size - 1) / ((sends[steady.last()] - sends[steady.first()]) / 1e9)
        val steadyLatency = steady.maxOf { (arrivals[it].first - sends[it]) / 1e6 }
        val lowest = links.minOf { it.second }
        val inSlowAt = links.filter { it.first in slowStart..slowEnd }
        val inSlow = inSlowAt.map { it.second }
        // The last change during the slow link: from then on the encoder needs at most one GOP (1 s) to follow.
        val settleMs = inSlowAt.lastOrNull()?.let { (it.first - slowStart) / 1e6 } ?: -1.0
        val back = links.lastOrNull()
        val restoreMs = back?.let { (it.first - slowEnd) / 1e6 } ?: -1.0
        val latency = arrivals.indices.map { (arrivals[it].first - sends[it]) / 1e6 }
        val errors = decodeErrors(link.hu.received(), work, "adaptive")
        println("QA-17 E adaptive, link at ${linkRate * 8 / 1000} kbit/s for %.0f s: first change after %.0f ms, settled after %.1f s, link bitrates ${links.map { it.second / 1000 }} kbit/s, last 3 s of the slow link %.2f fps with $steadyRefused refused and at most %.0f ms latency (whole run: $refused refused), back to ${(back?.second ?: 0) / 1000} kbit/s %.1f s after recovery, max latency %.0f ms, decoder errors: ${errors.ifEmpty { "none" }}"
            .format((slowEnd - slowStart) / 1e9, reaction, settleMs / 1000, steadyFps, steadyLatency, restoreMs / 1000, latency.max()))
        check(reaction <= Criteria.ADAPT_REACTION_MS) { "slow reaction" }
        check(inSlow.isNotEmpty() && inSlow.last() <= linkRate * 8) { "the link bitrate did not settle under the link rate" }
        check(settleMs <= Criteria.ADAPT_SETTLE_MS) { "slow to settle" }
        check(lowest >= 500_000)
        check(steadyRefused == 0 && steadyFps >= 29.4 && steadyLatency <= Criteria.ADAPT_STEADY_LATENCY_MS) {
            "the picture is not smooth once adapted"
        }
        check(back != null && back.second == negotiated && restoreMs <= Criteria.ADAPT_RESTORE_MS) { "bitrate not restored" }
        check(latency.max() <= Criteria.BACKLOG_MAX_MS)
        check(errors.isEmpty())
    }
    return 1
}

fun main(args: Array<String>) {
    val dir = File(args[0])
    val work = File(dir, "out17").apply { mkdirs() }
    println("QA-17 criteria: delivered bitrate within +/-${(Criteria.DELIVERED_TOLERANCE * 100).toInt()}% of negotiated, exactly ${Criteria.HEADER_BYTES_PER_MESSAGE} header bytes per VIDEO message, constrained goodput >= ${(Criteria.GOODPUT_MIN * 100).toInt()}% of the link, backlog <= ${Criteria.BACKLOG_MAX_MS} ms, recovery <= ${Criteria.RECOVERY_MS} ms; adaptive: first change <= ${Criteria.ADAPT_REACTION_MS} ms, last change on the slow link <= ${Criteria.ADAPT_SETTLE_MS} ms, no refused frame, >= 29.4 fps and latency <= ${Criteria.ADAPT_STEADY_LATENCY_MS} ms in the last 3 s of the slow link, negotiated bitrate again <= ${Criteria.ADAPT_RESTORE_MS} ms after recovery")
    val a = partA()
    val b = partB()
    val c = partC(dir, work)
    val d = partD(dir, work)
    val e = partE(dir, work)
    check(a == 35 && b == 3 && c == 4 && d == 1 && e == 1)
    println("QA-17 PASS: 35 negotiation, 3 key-frame ceiling, 4 delivered-bitrate, 1 constrained link without and 1 with adaptive bitrate")
    println("QA-17 LIMITATION: libx264 stands in for phone encoders (MediaCodec rate control differs); loopback link; ceilings follow documented head unit quirks, not measurements on those vehicles")
}
