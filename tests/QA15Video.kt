import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import carlife.phone.video.AnnexB
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/*
 * QA-15 video integrity. Real H.264 streams (libx264) go frame by frame through CarLifeSession and a real
 * StreamTransport over a loopback TCP socket. A head-unit side parses the outer frames with the production
 * FrameParser/InnerAssembler, reassembles VIDEO_DATA and the result is compared byte for byte with the expected
 * stream and decoded frame by frame (FFmpeg framemd5) against the decoded source. Frames that the session drops on
 * purpose (before START, while paused, before the first key frame after a pause or a new codec configuration) are
 * predicted independently and must be exactly the frames missing from the head unit's decoded output.
 */

private class Stream(val csd: ByteArray, val frames: List<ByteArray>, val keys: List<Boolean>)

/** NAL units with their start codes. */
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

private fun nalType(n: ByteArray): Int = n[if (n[2].toInt() == 1) 3 else 4].toInt() and 0x1F
private fun firstMbZero(n: ByteArray): Boolean = n[(if (n[2].toInt() == 1) 3 else 4) + 1].toInt() and 0x80 != 0

/** Splits an Annex-B file into access units like MediaCodec: SPS/PPS in a separate config buffer, not in frames. */
private fun load(file: File): Stream {
    val csd = ByteArrayOutputStream()
    val frames = ArrayList<ByteArray>()
    var cur = ByteArrayOutputStream()
    var vcl = false
    for (n in nals(file.readBytes())) {
        val t = nalType(n)
        val startsAu = vcl && (t in listOf(6, 7, 8, 9) || (t in 1..5 && firstMbZero(n)))
        if (startsAu) {
            frames += cur.toByteArray(); cur = ByteArrayOutputStream(); vcl = false
        }
        if (t == AnnexB.NAL_SPS || t == AnnexB.NAL_PPS) {
            if (frames.isEmpty()) csd.write(n)
            continue
        }
        cur.write(n)
        if (t in 1..5) vcl = true
    }
    if (vcl) frames += cur.toByteArray()
    check(csd.size() > 0 && frames.isNotEmpty())
    return Stream(csd.toByteArray(), frames, frames.map { AnnexB.isKeyFrame(it) })
}

/** One md5 per decoded frame, in display order; the decoder must report no error. */
private fun decode(bytes: ByteArray, work: File, name: String): List<String> {
    val f = File(work, "$name.h264").apply { writeBytes(bytes) }
    val p = ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-i", f.path, "-autoscale", "0", "-f", "framemd5", "-")
        .redirectErrorStream(false).start()
    val out = p.inputStream.bufferedReader().readText()
    val err = p.errorStream.bufferedReader().readText()
    check(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0) { "ffmpeg failed for $name: $err" }
    check(err.isBlank()) { "decoder errors in $name: $err" }
    return out.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringAfterLast(',').trim() }
}

/** The head unit end of the loopback link. */
private class HeadUnit(val socket: Socket) {
    private val bytes = ByteArrayOutputStream()
    val pieces = ArrayList<Int>()
    @Volatile var desyncs = 0
    @Volatile var failure: Throwable? = null
    private val parser = FrameParser(onDesync = { desyncs++ })
    private val assembler = InnerAssembler()

    init {
        Thread({
            val buf = ByteArray(Wire.CHUNK)
            try {
                while (true) {
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    parser.feed(buf, 0, n) { ch, inner -> assembler.feed(ch, inner) { c, m -> onMessage(c, m) } }
                }
            } catch (e: Exception) {
                if (!socket.isClosed) { failure = e; e.printStackTrace() }
            }
        }, "qa15-head-unit").apply { isDaemon = true; start() }
    }

    private fun onMessage(channel: Int, inner: ByteArray) {
        if (channel != Channel.VIDEO) return
        val m = checkNotNull(Wire.parseData(inner))
        check(!m.truncated)
        if (m.type != MsgType.VIDEO_DATA || m.data.isEmpty()) return
        synchronized(this) { bytes.write(m.data); pieces += m.data.size }
    }

    fun received(): ByteArray = synchronized(this) { bytes.toByteArray() }

    fun cmd(type: Int, body: ByteArray? = null) = synchronized(socket) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) socket.getOutputStream().write(part)
        socket.getOutputStream().flush()
    }
}

private class Link(fixSps: Boolean, channel: String?, w: Int = 1280, h: Int = 720) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val phone = Socket(InetAddress.getLoopbackAddress(), server.localPort)
    val hu = HeadUnit(server.accept())
    val transport = StreamTransport.fromSocket(phone)
    val listener = RecordingListener()
    val session = CarLifeSession(
        transport,
        SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = fixSps),
        listener,
    )

    init {
        session.start()
        hu.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        listener.await("connected 2.0")
        if (channel != null) {
            hu.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic(channel))
            listener.await("identified")
        }
        hu.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(w, h, 30))
        listener.await("video config")
    }

    fun start() {
        val before = listener.count("video start")
        hu.cmd(MsgType.VIDEO_ENCODER_START)
        waitFor("video start") { listener.count("video start") > before }
    }

    fun pause() {
        val before = listener.count("video pause")
        hu.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        waitFor("video pause") { listener.count("video pause") > before }
    }

    /** Sends one frame after the queue has room, so that no frame is lost to backpressure in integrity cases. */
    fun send(frame: ByteArray): Boolean {
        waitFor("video queue room") { transport.queuedVideoFrames <= 2 }
        return session.sendVideoFrame(frame)
    }

    fun receive(expected: Int): ByteArray {
        waitFor("$expected video bytes (have ${hu.received().size})", 30_000) {
            check(hu.failure == null) { "head unit reader failed: ${hu.failure}" }
            hu.received().size >= expected
        }
        Thread.sleep(50)
        return hu.received()
    }

    override fun close() {
        session.close()
        hu.socket.close()
        server.close()
    }
}

private fun waitFor(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) {
        check(System.nanoTime() < end) { "timeout waiting for $what" }
        Thread.sleep(1)
    }
}

/** Everything the session should put on the wire for [frames] after a START: config in front of the first IDR. */
private fun expectedWire(s: Stream, csd: ByteArray = s.csd, range: IntRange = s.frames.indices): ByteArray {
    val out = ByteArrayOutputStream()
    var pending = true
    for (i in range) {
        if (pending && !s.keys[i]) continue
        if (pending) out.write(csd)
        pending = false
        out.write(s.frames[i])
    }
    return out.toByteArray()
}

fun main(args: Array<String>) {
    val dir = File(args[0])
    val work = File(dir, "out").apply { mkdirs() }
    val base = load(File(dir, "base.h264"))
    val long = load(File(dir, "longgop.h264"))
    val wide = load(File(dir, "wide.h264"))
    val drops = load(File(dir, "drops.h264"))
    val lvl = load(File(dir, "level52.h264"))
    val src = mapOf(
        "base" to decode(File(dir, "base.h264").readBytes(), work, "src-base"),
        "long" to decode(File(dir, "longgop.h264").readBytes(), work, "src-long"),
        "wide" to decode(File(dir, "wide.h264").readBytes(), work, "src-wide"),
        "drops" to decode(File(dir, "drops.h264").readBytes(), work, "src-drops"),
        "lvl" to decode(File(dir, "level52.h264").readBytes(), work, "src-lvl"),
    )
    check(src.getValue("base").size == base.frames.size && src.getValue("long").size == long.frames.size)
    check(src.getValue("drops").size == drops.frames.size && src.getValue("wide").size == wide.frames.size)
    check(long.keys.count { it } == 1 && long.frames.size == 300) { "long GOP fixture must have one IDR" }
    var passed = 0
    var frames = 0

    fun exact(name: String, s: Stream, key: String, channel: String? = null, extra: (HeadUnit) -> Unit = {}) {
        Link(fixSps = false, channel = channel).use { l ->
            l.start()
            check(l.send(s.csd)) // the encoder's codec config buffer comes first
            for (f in s.frames) check(l.send(f)) { "$name: frame refused" }
            val want = expectedWire(s)
            val got = l.receive(want.size)
            check(got.contentEquals(want)) { "$name: wire bytes differ" }
            check(decode(got, work, name) == src.getValue(key)) { "$name: decoded frames differ" }
            check(l.hu.desyncs == 0)
            extra(l.hu)
            frames += s.frames.size
        }
        passed++
        println("QA-15 $name: ${s.frames.size}/${s.frames.size} frames byte-exact and decoded identically")
    }

    exact("baseline 720p GOP 30", base, "base")
    exact("high profile long GOP 300 with B-frames", long, "long")
    exact("small-packet head unit (15000 B VIDEO_DATA)", base, "base", HeadUnitProfile.MAZDA_SMALL_PACKET_CHANNEL) { hu ->
        check(hu.pieces.all { it <= HeadUnitProfile.SMALL_VIDEO_PACKET }) { "piece above the packet limit" }
        check(hu.pieces.size > base.frames.size) { "no frame was split" }
    }

    // Intentional drops: before START, before the first key frame, while paused, after resume until a key frame.
    Link(fixSps = false, channel = null).use { l ->
        val accepted = ArrayList<Int>()
        val keys = drops.keys.withIndex().filter { it.value }.map { it.index }
        check(keys.size >= 5) { "drops fixture needs short GOPs" }
        val startAt = 5
        val pauseAt = keys[3] + 3
        val resumeAt = keys[4] - 4
        var pending = true
        check(l.send(drops.csd))
        for ((i, f) in drops.frames.withIndex()) {
            if (i == startAt) { l.start(); pending = true }
            if (i == pauseAt) l.pause()
            if (i == resumeAt) { l.start(); pending = true }
            val live = i >= startAt && (i < pauseAt || i >= resumeAt)
            val predicted = live && (!pending || drops.keys[i])
            if (predicted) pending = false
            val sent = l.send(f)
            check(sent == predicted) { "frame $i: sent=$sent, predicted=$predicted" }
            if (sent) accepted += i
        }
        val want = ByteArrayOutputStream()
        var first = true
        for (i in accepted) {
            if (first || i == keys.first { it >= resumeAt }) want.write(drops.csd)
            first = false
            want.write(drops.frames[i])
        }
        val got = l.receive(want.size())
        check(got.contentEquals(want.toByteArray())) { "drops: wire bytes differ" }
        val decoded = decode(got, work, "drops")
        check(decoded == accepted.map { src.getValue("drops")[it] }) { "drops: decoded frames differ" }
        frames += drops.frames.size
        passed++
        println("QA-15 intentional drops: ${accepted.size} sent, ${drops.frames.size - accepted.size} dropped exactly as predicted (before START, before key frame, paused, after resume); every sent frame decoded identically")
    }

    // Resolution change 1280x720 -> 1920x720 by an encoder restart (PAUSE, new config, START).
    Link(fixSps = false, channel = null).use { l ->
        l.start()
        val cut = 45
        check(l.send(base.csd))
        for (i in 0 until cut) check(l.send(base.frames[i]))
        l.pause()
        l.session.setCodecConfig(wide.csd)
        l.start()
        for (f in wide.frames) check(l.send(f))
        val want = expectedWire(base, range = 0 until cut) + expectedWire(wide)
        val got = l.receive(want.size)
        check(got.contentEquals(want)) { "restart resolution change: wire bytes differ" }
        check(decode(got, work, "restart") == src.getValue("base").take(cut) + src.getValue("wide"))
        frames += cut + wide.frames.size
        passed++
        println("QA-15 resolution change by encoder restart: ${cut + wide.frames.size} frames decoded identically across 1280x720 -> 1920x720")
    }

    // Resolution change mid-stream: a new config-only buffer, then the new IDR, without PAUSE/START.
    Link(fixSps = false, channel = null).use { l ->
        l.start()
        val cut = 45
        check(l.send(base.csd))
        for (i in 0 until cut) check(l.send(base.frames[i]))
        check(l.send(wide.csd)) // config-only buffer, as MediaCodec delivers it after a reconfiguration
        for (f in wide.frames) check(l.send(f))
        val want = expectedWire(base, range = 0 until cut) + expectedWire(wide)
        val got = l.receive(want.size)
        check(got.contentEquals(want)) { "mid-stream resolution change: new parameter sets not sent before the IDR" }
        check(decode(got, work, "midstream") == src.getValue("base").take(cut) + src.getValue("wide"))
        frames += cut + wide.frames.size
        passed++
        println("QA-15 mid-stream reconfiguration: new SPS/PPS sent in front of the next IDR; ${cut + wide.frames.size} frames decoded identically")
    }

    // SPS level rewrite (fixSps): only the level byte changes, decoded pictures stay identical.
    Link(fixSps = true, channel = null).use { l ->
        l.start()
        check(l.send(lvl.csd))
        for (f in lvl.frames) check(l.send(f))
        val plain = expectedWire(lvl)
        val got = l.receive(plain.size)
        check(got.size == plain.size)
        val diff = plain.indices.filter { plain[it] != got[it] }
        check(diff.size in 1..2 && diff.all { it < lvl.csd.size }) { "fixSps changed bytes outside the SPS: $diff" }
        check(AnnexB.describeSps(got)!!.endsWith("level_idc=31")) { AnnexB.describeSps(got).toString() }
        check(decode(got, work, "fixsps") == src.getValue("lvl"))
        frames += lvl.frames.size
        passed++
        println("QA-15 SPS level rewrite: ${AnnexB.describeSps(lvl.csd)} -> ${AnnexB.describeSps(got)}; ${lvl.frames.size} frames decoded identically")
    }

    check(passed == 7)
    println("QA-15 PASS: $passed/7 video integrity cases, $frames frames through a real loopback StreamTransport")
    println("QA-15 LIMITATION: software decoder (FFmpeg) and loopback TCP only; head unit hardware decoders and USB AOA timing are not covered")
}
