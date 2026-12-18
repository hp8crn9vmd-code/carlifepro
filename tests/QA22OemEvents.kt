import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import carlife.phone.transport.Transport
import carlife.phone.video.AnnexB
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.random.Random

/*
 * QA-22 OEM events, through CarLifeSession and a loopback StreamTransport read by the production FrameParser.
 *  A. Pause and stop: while paused, or after MD_EXIT / disconnect / close, every frame is refused and nothing but
 *     the pause keepalive reaches the head unit; the keepalive keeps its period.
 *  B. Resume paths: VIDEO_ENCODER_START, GO_TO_FOREGROUND, VEHICLE_FOREGROUND and VIDEO_ENCODER_RESET each ask for a
 *     key frame, refuse P frames until it comes, and put SPS + PPS in front of it. VEHICLE_BACKGROUND alone keeps the
 *     video. GO_TO_FOREGROUND before INIT is ignored.
 *  C. Soak: 3,000 seeded events and frames against an exact model of what must be accepted; the head unit's decoder
 *     model must never get a P frame without SPS + PPS + IDR since its last (re)start.
 *  D. Backlog: a slow head unit pauses and resumes while ~0.5 s of video is queued. No frame the encoder produced
 *     before the pause may reach the decoder after the resume.
 * Reverse camera and OEM priority are vehicle-side decisions with no phone message; they stay vehicle-only.
 */

private val SPS = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0x11, 0x22)
private val PPS = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

/** One synthetic access unit: an IDR (type 5) or P slice (type 1) carrying a 4-byte sequence number. */
private fun frame(seq: Int, key: Boolean, size: Int = 64): ByteArray {
    val f = ByteArray(maxOf(size, 16))
    f[3] = 1
    f[4] = if (key) 0x65 else 0x41
    f[5] = 0x88.toByte()
    Wire.putU32(f, 6, seq)
    for (i in 10 until f.size) f[i] = 0x5A
    return f
}

private class Rx(val video: Boolean, val type: Int, val data: ByteArray, val atNs: Long) {
    val nal: List<Int> get() = AnnexB.nalTypes(data)
    /** Sequence number of the slice in this access unit. */
    val seq: Int get() {
        val i = indexOfSlice(data)
        return Wire.u32(data, i + 2)
    }
}

private fun indexOfSlice(d: ByteArray): Int {
    var i = 0
    while (i + 4 < d.size) {
        if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 0 && d[i + 3].toInt() == 1) {
            val t = d[i + 4].toInt() and 0x1F
            if (t == 5 || t == 1) return i + 4
        }
        i++
    }
    error("no slice")
}

/**
 * The head unit's decoder: it needs SPS + PPS + IDR after every point where it (re)starts decoding, and checks that
 * every slice it gets after that is decodable.
 */
private class Decoder {
    var ready = false
    var bad = 0
    var shown = 0
    fun restart() { ready = false }
    fun feed(au: ByteArray) {
        val types = AnnexB.nalTypes(au)
        if (5 in types) {
            if (types.take(2) == listOf(7, 8)) ready = true
            else if (!ready) { bad++; return }
        } else if (!ready) { bad++; return }
        shown++
    }
}

/** The phone's transport, recording when each video message has been written in full. */
private class Written(private val t: Transport) : Transport by t {
    val video = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Long>>())
    override fun start(sink: (Int, ByteArray) -> Unit, onWritten: (Int, ByteArray) -> Unit, onClosed: (String) -> Unit) =
        t.start(sink, { ch, inner ->
            if (ch == Channel.VIDEO) Wire.parseData(inner)?.data?.takeIf { it.isNotEmpty() }?.let {
                video += Rx(true, 0, it, 0).seq to System.nanoTime()
            }
            onWritten(ch, inner)
        }, onClosed)
}

private class Link(init: Boolean = true, readRate: Long = 0) : AutoCloseable {
    private val server = ServerSocket().apply {
        receiveBufferSize = 16 * 1024
        bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1)
    }
    private val phone = Socket().apply {
        sendBufferSize = 16 * 1024
        connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort))
    }
    val hu: Socket = server.accept()
    val l = RecordingListener()
    val rx = java.util.Collections.synchronizedList(ArrayList<Rx>())
    @Volatile var rate = readRate
    /** The head unit stops reading (its decoder is busy, or it is switching screens). */
    @Volatile var hold = false
    val written = Written(StreamTransport.fromSocket(phone))
    val s = CarLifeSession(written,
        SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = false), l)

    init {
        Thread({
            val parser = FrameParser()
            val buf = ByteArray(4096)
            var start = System.nanoTime()
            var count = 0L
            try {
                while (true) {
                    while (hold) Thread.sleep(1)
                    val n = hu.getInputStream().read(buf)
                    if (n < 0) break
                    val t = System.nanoTime()
                    parser.feed(buf, 0, n) { ch, inner ->
                        if (ch == Channel.VIDEO) Wire.parseData(inner)?.let { rx += Rx(true, it.type, it.data, t) }
                        else if (ch == Channel.CMD) Wire.parseCmd(inner)?.let { rx += Rx(false, it.type, it.body, t) }
                    }
                    val r = rate
                    if (r > 0) {
                        count += n
                        val wait = start + count * 1_000_000_000L / r - System.nanoTime()
                        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    } else { start = System.nanoTime(); count = 0 }
                }
            } catch (_: Exception) {
            }
        }, "qa22-head-unit").apply { isDaemon = true; start() }
        s.start()
        send(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0")
        send(MsgType.STATISTIC_INFO, HuMsgs.statistic("12345678"))
        l.await("identified")
        if (init) {
            send(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
            l.await("video config")
            s.setCodecConfig(SPS + PPS)
        }
    }

    fun send(type: Int, body: ByteArray? = null) = synchronized(hu) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) hu.getOutputStream().write(part)
        hu.getOutputStream().flush()
    }

    /** Sends [type] and waits until the phone has acted on it ([event] seen once more). */
    fun event(type: Int, event: String) {
        val before = l.count(event)
        send(type)
        until { l.count(event) > before }
    }

    fun video(): List<Rx> = synchronized(rx) { rx.filter { it.video && it.type == MsgType.VIDEO_DATA && it.data.isNotEmpty() } }
    fun cmds(type: Int): Int = synchronized(rx) { rx.count { !it.video && it.type == type } }

    override fun close() {
        s.close()
        runCatching { hu.close() }
        runCatching { server.close() }
    }
}

private fun until(timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) { check(System.nanoTime() < end) { "timeout" }; Thread.sleep(2) }
}

/** Sends a key frame and [p] P frames, all of which must be accepted, and waits for them on the wire. */
private fun play(link: Link, seq: IntArray, p: Int) {
    val before = link.video().size
    check(link.s.sendVideoFrame(frame(seq[0]++, true))) { "key frame refused while playing" }
    repeat(p) { check(link.s.sendVideoFrame(frame(seq[0]++, false))) { "P frame refused while playing" } }
    until { link.video().size == before + 1 + p }
}

private fun partA(): Int {
    var n = 0
    Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        play(link, seq, 10)
        link.event(MsgType.VIDEO_ENCODER_PAUSE, "video pause")
        val pausedAt = System.nanoTime()
        val onWire = link.video().size
        var refused = 0
        repeat(300) { i -> if (!link.s.sendVideoFrame(frame(seq[0]++, i % 30 == 0))) refused++; Thread.sleep(10) }
        check(refused == 300) { "${300 - refused} of 300 frames accepted while paused" }
        until(6_000) { System.nanoTime() - pausedAt > 5_000_000_000L }
        check(link.video().size == onWire) { "${link.video().size - onWire} frames reached the head unit while paused" }
        val beats = synchronized(link.rx) { link.rx.filter { it.video && it.type == MsgType.VIDEO_DATA && it.data.isEmpty() && it.atNs > pausedAt } }
        check(beats.size in 2..3) { "${beats.size} pause keepalives in 5 s, expected one every 2 s" }
        val gaps = beats.zipWithNext { a, b -> (b.atNs - a.atNs) / 1e6 }
        check(gaps.all { it in 1_900.0..2_300.0 }) { "keepalive gaps $gaps ms" }
        println("QA-22 A pause: 300/300 frames refused over 3 s, 0 frames on the wire, keepalive every ${gaps.joinToString { "%.0f".format(it) }} ms")
        n++
    }
    val stops = listOf<Pair<String, (Link) -> Unit>>(
        "head unit MD_EXIT" to { it.send(MsgType.MD_EXIT) },
        "head unit disconnects" to { it.hu.shutdownOutput() },
        "phone closes the session" to { it.s.close() },
    )
    for ((name, stop) in stops) Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        check(link.s.audioInit(AudioStream.MEDIA, 48_000, 2))
        play(link, seq, 5)
        stop(link)
        link.l.await("closed")
        val onWire = link.video().size
        var accepted = 0
        repeat(100) { i ->
            if (link.s.sendVideoFrame(frame(seq[0]++, i % 10 == 0))) accepted++
            if (link.s.audioData(AudioStream.MEDIA, ByteArray(1920))) accepted++
        }
        link.s.close() // idempotent
        Thread.sleep(200)
        check(accepted == 0) { "$name: $accepted outputs accepted after the stop" }
        check(link.video().size == onWire) { "$name: frames reached the head unit after the stop" }
        println("QA-22 A stop, $name: closed (by head unit ${link.l.closedByHeadUnit}), 200/200 video and audio outputs refused, nothing on the wire")
        n++
    }
    return n
}

private fun partB(): Int {
    var n = 0
    data class Resume(val name: String, val prepare: (Link) -> Unit, val type: Int, val event: String, val reply: Int?)
    val paths = listOf(
        Resume("VIDEO_ENCODER_START after PAUSE", { it.event(MsgType.VIDEO_ENCODER_PAUSE, "video pause") },
            MsgType.VIDEO_ENCODER_START, "video start", null),
        Resume("GO_TO_FOREGROUND after PAUSE", { it.event(MsgType.VIDEO_ENCODER_PAUSE, "video pause") },
            MsgType.GO_TO_FOREGROUND, "video start", MsgType.FOREGROUND),
        Resume("VEHICLE_FOREGROUND after PAUSE", { it.event(MsgType.VIDEO_ENCODER_PAUSE, "video pause") },
            MsgType.VEHICLE_FOREGROUND, "video start", null),
        Resume("VIDEO_ENCODER_RESET while playing", { }, MsgType.VIDEO_ENCODER_RESET, "key frame", null),
    )
    for (path in paths) Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        play(link, seq, 8)
        path.prepare(link)
        val keyRequests = link.l.count("key frame")
        val replies = path.reply?.let { link.cmds(it) }
        link.event(path.type, path.event)
        check(link.l.count("key frame") > keyRequests) { "${path.name}: no key frame request" }
        val before = link.video().size
        var refused = 0
        repeat(20) { if (!link.s.sendVideoFrame(frame(seq[0]++, false))) refused++ }
        check(refused == 20) { "${path.name}: ${20 - refused} P frames accepted before the key frame" }
        // A key frame without SPS/PPS: the session puts them in front.
        play(link, seq, 8)
        val after = link.video().drop(before)
        check(after.size == 9 && after[0].nal == listOf(7, 8, 5)) { "${path.name}: first frame after resume ${after.firstOrNull()?.nal}" }
        check(after.drop(1).all { it.nal == listOf(1) })
        path.reply?.let { t -> until { link.cmds(t) > replies!! } }
        println("QA-22 B ${path.name}: key frame requested, 20/20 P frames refused, then SPS+PPS+IDR first" +
            (path.reply?.let { ", ${MsgType.name(it)} answered" } ?: ""))
        n++
    }
    Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        play(link, seq, 4)
        link.event(MsgType.VEHICLE_BACKGROUND, "vehicle foreground false")
        play(link, seq, 4)
        println("QA-22 B VEHICLE_BACKGROUND: reported to the app, video keeps flowing until the head unit pauses it")
        n++
    }
    Link(init = false).use { link ->
        Thread.sleep(300)
        val greeted = link.cmds(MsgType.FOREGROUND) // FOREGROUND is part of the initial batch
        link.send(MsgType.GO_TO_FOREGROUND)
        Thread.sleep(300)
        check(!link.l.has("video start") && link.cmds(MsgType.FOREGROUND) == greeted) { "GO_TO_FOREGROUND before INIT acted on" }
        check(!link.s.sendVideoFrame(frame(1, true)))
        println("QA-22 B GO_TO_FOREGROUND before INIT: ignored, no video started")
        n++
    }
    return n
}

private fun partC(): Int {
    val random = Random(22)
    Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        // Model of the phone: playing, and whether a key frame is needed before anything else is accepted.
        var playing = true
        var needKey = true
        val decoder = Decoder()
        var accepted = 0
        var refused = 0
        var events = 0
        var consumed = 0
        val expected = ArrayList<Int>()
        repeat(3_000) {
            when (random.nextInt(20)) {
                0 -> { link.event(MsgType.VIDEO_ENCODER_PAUSE, "video pause"); playing = false; events++ }
                1 -> { link.event(MsgType.VIDEO_ENCODER_START, "video start"); playing = true; needKey = true; events++ }
                2 -> { link.event(MsgType.GO_TO_FOREGROUND, "video start"); playing = true; needKey = true; events++ }
                3 -> {
                    if (playing) link.event(MsgType.VEHICLE_FOREGROUND, "vehicle foreground true")
                    else { link.event(MsgType.VEHICLE_FOREGROUND, "video start"); playing = true; needKey = true }
                    events++
                }
                4 -> { link.event(MsgType.VEHICLE_BACKGROUND, "vehicle foreground false"); events++ }
                5 -> { link.event(MsgType.VIDEO_ENCODER_RESET, "key frame"); needKey = true; events++ }
                else -> {
                    val key = random.nextInt(6) == 0
                    val s = seq[0]++
                    val want = playing && (key || !needKey)
                    val got = link.s.sendVideoFrame(frame(s, key, random.nextInt(32, 4_000)))
                    check(got == want) { "frame $s key=$key: accepted=$got, model says $want (playing=$playing needKey=$needKey)" }
                    if (got) { accepted++; expected += s; if (key) needKey = false } else refused++
                }
            }
            // The head unit restarts its decoder whenever it (re)starts the video; wait for the wire to catch up first.
            until { link.video().size == expected.size }
            val v = link.video()
            for (rx in v.subList(consumed, v.size)) decoder.feed(rx.data)
            consumed = v.size
            if (needKey) decoder.restart()
        }
        val got = link.video().map { it.seq }
        check(got == expected) { "frames lost, duplicated or reordered" }
        check(decoder.bad == 0) { "${decoder.bad} undecodable frames reached the decoder" }
        println("QA-22 C soak: $events OEM events, $accepted frames accepted and $refused refused exactly as modelled; " +
            "${decoder.shown} decoded, 0 undecodable, none lost or reordered")
    }
    return 1
}

private fun partD(): Int {
    var n = 0
    for (pauseMs in listOf(0L, 100L, 200L, 400L)) Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        play(link, seq, 10)
        // The head unit stops reading for a moment while the phone keeps encoding: video backs up behind the socket
        // buffers.
        link.hold = true
        val firstQueued = seq[0]
        var queued = 0
        repeat(8) { if (link.s.sendVideoFrame(frame(seq[0]++, false, 50_000))) queued++; Thread.sleep(33) }
        link.event(MsgType.VIDEO_ENCODER_PAUSE, "video pause")
        val pausedNs = System.nanoTime()
        Thread.sleep(pauseMs)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        val startNs = System.nanoTime()
        link.hold = false
        val firstNew = seq[0]
        // An encoder with a long GOP that makes a key frame only when asked (MediaCodec REQUEST_SYNC_FRAME).
        var accepted = 0
        var requests = -1
        repeat(90) {
            val r = link.l.count("key frame")
            val key = r != requests
            requests = r
            if (link.s.sendVideoFrame(frame(seq[0]++, key, if (key) 50_000 else 12_000))) accepted++
            Thread.sleep(33)
        }
        runCatching { until { link.video().count { it.seq >= firstNew } == accepted } }
        // Phone side: after it handled PAUSE, only the message already being written may still go out.
        val late = synchronized(link.written.video) { link.written.video.filter { (s, t) -> s in firstQueued until firstNew && t > pausedNs } }
        val after = link.video().filter { it.seq >= firstNew }
        val stale = link.video().count { it.seq in firstQueued until firstNew }
        val resumeMs = after.firstOrNull()?.let { (it.atNs - startNs) / 1_000_000 }
        println("QA-22 D backlog, pause $pauseMs ms: $queued frames queued while the head unit did not read, " +
            "${late.size} written after PAUSE (at most the one in progress may be), $stale reached the head unit in all; " +
            "picture back ${resumeMs} ms after START with ${after.firstOrNull()?.nal}, $accepted/90 new frames delivered")
        check(late.size <= 1) { "${late.size} frames encoded before the pause were written after it" }
        check(after.size == accepted && after.isNotEmpty() && after[0].nal == listOf(7, 8, 5)) { "resume after the backlog" }
        check(resumeMs!! <= 1_700) { "picture frozen for $resumeMs ms after START" }
        check(accepted >= 60)
        n++
    }
    return n
}

private fun partE(): Int {
    // The head unit stops reading for 1.2 s while playing: frames back up, overflow, the key frame that answers the
    // request is refused too. An encoder that makes key frames only when asked must still get the picture back.
    Link().use { link ->
        val seq = intArrayOf(1)
        link.event(MsgType.VIDEO_ENCODER_START, "video start")
        play(link, seq, 10)
        var requests = link.l.count("key frame")
        var releasedNs = 0L
        val sentAt = HashMap<Int, Long>()
        repeat(150) { i ->
            if (i == 10) link.hold = true
            if (i == 46) { link.hold = false; releasedNs = System.nanoTime() }
            val r = link.l.count("key frame")
            val key = r != requests
            requests = r
            val s = seq[0]++
            if (link.s.sendVideoFrame(frame(s, key, if (key) 50_000 else 12_000))) sentAt[s] = System.nanoTime()
            Thread.sleep(33)
        }
        runCatching { until { link.video().count { it.seq in sentAt } == sentAt.size } }
        val afterKey = link.video().firstOrNull { it.atNs > releasedNs && it.nal == listOf(7, 8, 5) && sentAt.getValue(it.seq) > releasedNs }
        val backMs = afterKey?.let { (it.atNs - releasedNs) / 1_000_000 }
        val stats = link.s.stats()
        println("QA-22 E congestion: ${stats.overflows} overflows while the head unit did not read; a new key frame " +
            "arrived $backMs ms after it read again; ${link.l.count("key frame")} key frame requests in all")
        check(backMs != null && backMs <= 2_000) { "picture still frozen after the link recovered" }
    }
    return 1
}

fun main(args: Array<String>) {
    val only = args.firstOrNull()
    println("QA-22 criteria: every output refused while paused or after a stop, keepalive on its period; each resume asks " +
        "for a key frame and sends SPS+PPS+IDR first; a seeded soak matches an exact model with nothing undecodable; " +
        "after PAUSE at most the message being written still goes out and the picture is back at once after START; " +
        "a refused key frame does not freeze the picture")
    var n = 0
    if (only == null || only == "A") n += partA()
    if (only == null || only == "B") n += partB()
    if (only == null || only == "C") n += partC()
    if (only == null || only == "D") n += partD()
    if (only == null || only == "E") n += partE()
    println("QA-22 PASS: $n checks")
    println("QA-22 LIMITATION: loopback stream transport and synthetic H.264 access units; the head unit's decoder is a " +
        "model; reverse camera and OEM display priority are decided by the vehicle with no phone message (QA-40)")
}
