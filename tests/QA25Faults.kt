package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.*
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/*
 * QA-25 fault injection. A seeded fault proxy sits between the phone's StreamTransport and a head unit on loopback;
 * the head unit side reads with the production FrameParser. Each fault must end in bounded recovery (the session
 * keeps working and the data after the fault arrives exactly) or a clean terminal state (the session ends within a
 * bound with a reason, everything closed, nothing thrown):
 *  A. delay: 0-40 ms on every chunk, both directions;
 *  B. fragmentation: every chunk cut into 1-7 byte writes, both directions;
 *  C. garbage: random bytes injected between the head unit's messages (lost framing);
 *  D. malformed protocol: truncated, oversized and nonsense CMD and TOUCH messages from the head unit;
 *  E. EOF in the middle of a message, at seeded offsets;
 *  F. stall: the head unit stops reading for 2.5 s, then reads again;
 *  G. a listener that throws from every callback;
 *  H. resource exhaustion: the route cannot open ("Too many open files") on every attempt;
 *  I. permission revoked: the route is denied after a lost link;
 *  J. codec failure: the capture side reports its encoder failed while playing.
 */

private val uncaught = AtomicInteger()

private fun now() = System.nanoTime()
private fun until(ms: Long, what: String, cond: () -> Boolean) {
    val end = now() + ms * 1_000_000
    while (!cond()) { check(now() < end) { "timeout: $what" }; Thread.sleep(2) }
}

private fun frame(seq: Int, key: Boolean, size: Int = 600): ByteArray {
    val f = ByteArray(size)
    f[3] = 1; f[4] = if (key) 0x65 else 0x41; f[5] = 0x88.toByte()
    Wire.putU32(f, 6, seq)
    return f
}
private val CSD = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

/** Forwards bytes from [src] to [dst], applying [fault] to every chunk read. */
private fun pump(name: String, src: InputStream, dst: OutputStream, fault: (ByteArray, OutputStream) -> Unit) =
    Thread({
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                fault(buf.copyOf(n), dst)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { dst.close() }
        }
    }, name).apply { isDaemon = true; start() }

private class Faulty(
    val up: (ByteArray, OutputStream) -> Unit = { b, o -> o.write(b); o.flush() },   // phone -> head unit
    val down: (ByteArray, OutputStream) -> Unit = { b, o -> o.write(b); o.flush() }, // head unit -> phone
    config: SessionConfig = SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = false),
    val listener: RecordingListener = RecordingListener(),
    sessionListener: SessionListener = listener,
) : AutoCloseable {
    private val loop = InetAddress.getLoopbackAddress()
    // Small socket buffers, as a USB accessory link has: a head unit that stops reading blocks the phone soon.
    private val phoneServer = ServerSocket().apply { receiveBufferSize = 16 * 1024; bind(InetSocketAddress(loop, 0), 1) }
    private val huServer = ServerSocket().apply { receiveBufferSize = 16 * 1024; bind(InetSocketAddress(loop, 0), 1) }
    val phone = Socket().apply { sendBufferSize = 16 * 1024; connect(InetSocketAddress(loop, phoneServer.localPort)) }
    private val proxyPhone = phoneServer.accept()
    private val proxyHu = Socket().apply { sendBufferSize = 16 * 1024; connect(InetSocketAddress(loop, huServer.localPort)) }
    val hu: Socket = huServer.accept()
    val video = CopyOnWriteArrayList<Int>()
    val cmds = CopyOnWriteArrayList<Int>()
    @Volatile var reading = true
    val s: CarLifeSession

    init {
        pump("qa25-up", proxyPhone.getInputStream(), proxyHu.getOutputStream(), up)
        pump("qa25-down", proxyHu.getInputStream(), proxyPhone.getOutputStream(), down)
        Thread({
            val parser = FrameParser()
            val buf = ByteArray(4096)
            try {
                while (true) {
                    while (!reading) Thread.sleep(5)
                    val n = hu.getInputStream().read(buf)
                    if (n < 0) break
                    parser.feed(buf, 0, n) { ch, inner ->
                        if (ch == Channel.VIDEO) Wire.parseData(inner)?.takeIf { it.type == MsgType.VIDEO_DATA && it.data.size >= 10 }
                            ?.let { d -> video += Wire.u32(d.data, indexOfSlice(d.data) + 2) }
                        else if (ch == Channel.CMD) Wire.parseCmd(inner)?.let { cmds += it.type }
                    }
                }
            } catch (_: Exception) {
            }
        }, "qa25-hu").apply { isDaemon = true; start() }
        s = CarLifeSession(StreamTransport.fromSocket(phone), config, sessionListener)
        s.start()
    }

    fun raw(bytes: ByteArray) = synchronized(hu) { hu.getOutputStream().write(bytes); hu.getOutputStream().flush() }
    fun send(channel: Int, type: Int, body: ByteArray? = null) = synchronized(hu) {
        for (part in Wire.writeSequence(channel, Wire.cmdInner(type, body))) hu.getOutputStream().write(part)
        hu.getOutputStream().flush()
    }

    fun connectAndPlay() {
        send(Channel.CMD, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        listener.await("connected 2.0", 5_000)
        send(Channel.CMD, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        send(Channel.CMD, MsgType.VIDEO_ENCODER_START)
        listener.await("video start", 5_000)
        s.setCodecConfig(CSD)
    }

    /** Sends [n] frames (a key frame first) and requires all of them to arrive exactly and in order. */
    fun stream(first: Int, n: Int, pace: Long = 4) {
        val before = video.size
        for (i in 0 until n) {
            check(s.sendVideoFrame(frame(first + i, i == 0), i == 0)) { "frame ${first + i} refused" }
            if (pace > 0) Thread.sleep(pace)
        }
        until(15_000, "$n frames") { video.size == before + n }
        check(video.subList(before, video.size) == (first until first + n).toList()) { "frames lost or reordered" }
    }

    fun touchesArrive(n: Int, from: Int) {
        // Messages sent before may still be in flight: the last n touches must be exactly these, in order.
        repeat(n) { i -> send(Channel.TOUCH, MsgType.TOUCH_ACTION, PbWriter().int32(1, 2).int32(2, from + i).int32(3, 7).toByteArray()) }
        val want = (from until from + n).toList()
        until(5_000, "$n touches") { synchronized(listener.touches) { listener.touches.takeLast(n).map { it.x to it.y } } == want.map { it to 7 } }
    }

    override fun close() {
        s.close()
        listOf(phone, proxyPhone, proxyHu, hu).forEach { runCatching { it.close() } }
        runCatching { phoneServer.close() }; runCatching { huServer.close() }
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
    return 0
}

private fun partA(): Int {
    val r = Random(2501)
    val delay: (ByteArray, OutputStream) -> Unit = { b, o -> Thread.sleep(r.nextLong(0, 40)); o.write(b); o.flush() }
    Faulty(up = delay, down = delay).use { f ->
        f.connectAndPlay(); f.stream(1, 200, pace = 5); f.touchesArrive(50, 100)
    }
    println("QA-25 A delay 0-40 ms per chunk both ways: connected, 200/200 frames and 50/50 touches exact and in order")
    return 1
}

private fun partB(): Int {
    val r = Random(2502)
    val frag: (ByteArray, OutputStream) -> Unit = { b, o ->
        var off = 0
        while (off < b.size) { val n = minOf(b.size - off, r.nextInt(1, 8)); o.write(b, off, n); o.flush(); off += n }
    }
    Faulty(up = frag, down = frag).use { f ->
        f.connectAndPlay(); f.stream(1, 200); f.touchesArrive(50, 100)
    }
    println("QA-25 B fragmentation into 1-7 byte writes both ways: 200/200 frames and 50/50 touches exact")
    return 1
}

private fun partC(): Int {
    val r = Random(2503)
    var n = 0
    Faulty().use { f ->
        f.connectAndPlay()
        repeat(40) { round ->
            // A burst of garbage on the head unit's side, then valid messages again.
            f.raw(ByteArray(r.nextInt(1, 300)) { r.nextInt(256).toByte() })
            // The parser may consume the start of the next message while it searches; send a few until one lands.
            val before = f.listener.touches.size
            var x = 10_000 + round * 100
            val end = now() + 5_000_000_000L
            while (f.listener.touches.size == before) {
                check(now() < end) { "framing never recovered after garbage burst $round" }
                f.send(Channel.TOUCH, MsgType.TOUCH_ACTION, PbWriter().int32(1, 2).int32(2, x++).int32(3, 1).toByteArray())
                Thread.sleep(5)
            }
            n++
        }
        check(!f.listener.has("closed")) { "session closed by garbage" }
        f.touchesArrive(50, 100)
        f.stream(1, 50)
        val st = f.s.stats()
        println("QA-25 C garbage: 40 random bursts from the head unit; framing lost ${st.framingLost}, recovered ${st.framingRecovered}; " +
            "session stayed up, touches and 50/50 frames exact afterwards")
    }
    return 1
}

private fun partD(): Int {
    val r = Random(2504)
    Faulty().use { f ->
        f.connectAndPlay()
        val types = listOf(MsgType.VIDEO_ENCODER_INIT, MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE, MsgType.HU_INFO,
            MsgType.STATISTIC_INFO, MsgType.CARLIFE_DATA_SUBSCRIBE, MsgType.MODULE_CONTROL, MsgType.HU_FEATURE_CONFIG_RESPONSE,
            MsgType.CHANGE_MD_THEME, MsgType.HU_RSA_PUBLIC_KEY_RESPONSE, MsgType.CAR_GPS, MsgType.CAR_VELOCITY,
            MsgType.HU_GEAR_INFO, MsgType.BT_HFP_INDICATION, 0x0001ABCD, 0)
        repeat(2_000) {
            val body = ByteArray(r.nextInt(0, 64)) { r.nextInt(256).toByte() }
            when (r.nextInt(4)) {
                0 -> f.send(Channel.CMD, types.random(r), body)
                1 -> f.send(Channel.TOUCH, listOf(MsgType.TOUCH_ACTION, MsgType.TOUCH_ACTION_DOWN, MsgType.TOUCH_CAR_HARD_KEY_CODE).random(r), body)
                2 -> { // declared length larger than what follows
                    val inner = Wire.cmdInner(types.random(r), body)
                    Wire.putU16(inner, 0, minOf(0xFFFF, body.size + r.nextInt(1, 500)))
                    for (p in Wire.writeSequence(Channel.CMD, inner)) f.raw(p)
                }
                else -> f.raw(Wire.outerHeader(Channel.CMD, 4) + byteArrayOf(0, 0, 0, 0)) // shorter than an inner header
            }
        }
        check(!f.listener.has("closed")) { "session closed by malformed messages" }
        f.touchesArrive(50, 100)
        f.stream(1, 50)
        println("QA-25 D malformed protocol: 2,000 nonsense, truncated and short messages from the head unit; " +
            "session stayed up, then 50/50 touches and 50/50 frames exact")
    }
    return 1
}

private fun partE(): Int {
    val r = Random(2505)
    var cases = 0
    repeat(30) {
        val cutAt = r.nextInt(1, 40)
        Faulty().use { f ->
            f.connectAndPlay()
            // A message is cut after [cutAt] bytes and the head unit closes.
            val msg = Wire.writeSequence(Channel.CMD, Wire.cmdInner(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE, Msgs.frameRate(15))).reduce { a, b -> a + b }
            f.raw(msg.copyOf(minOf(cutAt, msg.size - 1)))
            val t0 = now()
            f.hu.shutdownOutput()
            f.listener.await("closed", 3_000)
            val ms = (now() - t0) / 1_000_000
            check(f.listener.closedByHeadUnit == true) { "EOF not reported as the head unit's" }
            check(!f.s.sendVideoFrame(frame(1, true), true)) { "output accepted after EOF" }
            check(ms < 3_000)
            cases++
        }
    }
    println("QA-25 E EOF mid-message at 30 seeded offsets: every session closed by the head unit within 3 s, outputs refused after")
    check(cases == 30)
    return 1
}

private fun partF(): Int {
    Faulty(config = SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false, fixSps = false, writeStallMs = 1_000)).use { f ->
        f.connectAndPlay()
        f.stream(1, 20)
        f.reading = false
        val t0 = now()
        var refused = 0
        var seq = 1000
        var requests = f.listener.count("key frame")
        while (now() - t0 < 2_500_000_000L) {
            val r = f.listener.count("key frame")
            val key = r != requests
            requests = r
            if (!f.s.sendVideoFrame(frame(seq++, key, 20_000), key)) refused++
            Thread.sleep(33)
        }
        f.listener.await("stall true", 2_000)
        val queued = f.s.stats().queuedVideoBytes
        check(queued < 2_000_000) { "$queued bytes queued during the stall" }
        f.reading = true
        val requests2 = f.listener.count("key frame")
        f.listener.await("stall false", 5_000)
        until(2_000, "key frame request after the stall") { f.listener.count("key frame") > requests2 }
        // After the stall the link carries new video again.
        until(5_000, "drain") { f.s.stats().queuedVideoFrames == 0 }
        f.stream(5_000, 30)
        println("QA-25 F stall 2.5 s: encoder told to suspend, $refused frames refused, queue bounded at ${queued / 1024} KiB; " +
            "after reading resumed the encoder was told to resume with a key frame and 30/30 new frames arrived")
    }
    return 1
}

private class Throwing(val r: RecordingListener) : SessionListener by r {
    val thrown = AtomicInteger()
    private fun boom(): Nothing { thrown.incrementAndGet(); throw IllegalStateException("app bug") }
    override fun onConnected(major: Int, minor: Int) { r.onConnected(major, minor); boom() }
    override fun onVideoConfig(config: VideoConfig) { r.onVideoConfig(config); boom() }
    override fun onVideoStart() { r.onVideoStart(); boom() }
    override fun onKeyFrameRequest() { r.onKeyFrameRequest(); boom() }
    override fun onTouch(event: TouchEvent) { r.onTouch(event); boom() }
    override fun onHardKey(code: Int) { r.onHardKey(code); boom() }
    override fun onHeadUnitIdentified(profile: HeadUnitProfile) { r.onHeadUnitIdentified(profile); boom() }
}

private fun partG(): Int {
    val l = RecordingListener()
    val throwing = Throwing(l)
    Faulty(listener = l, sessionListener = throwing).use { f ->
        f.send(Channel.CMD, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0", 5_000)
        f.send(Channel.CMD, MsgType.STATISTIC_INFO, HuMsgs.statistic("12345678"))
        f.send(Channel.CMD, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        f.send(Channel.CMD, MsgType.VIDEO_ENCODER_START)
        l.await("video start", 5_000)
        f.s.setCodecConfig(CSD)
        f.touchesArrive(20, 100)
        repeat(10) { f.send(Channel.TOUCH, MsgType.TOUCH_CAR_HARD_KEY_CODE, PbWriter().int32(1, 1 + it).toByteArray()) }
        until(5_000, "keys") { l.count("key 10") == 1 }
        f.stream(1, 50)
        check(!l.has("closed"))
        println("QA-25 G a listener throwing from every callback (${throwing.thrown.get()} exceptions): session kept working, " +
            "touches, keys and 50/50 frames exact")
    }
    return 1
}

private fun sdkSession(open: (Int) -> Transport, retries: Int, events: CopyOnWriteArrayList<Event>, outputs: CopyOnWriteArrayList<Output>? = null): ProjectionSession {
    val opens = AtomicInteger()
    val endpoint = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), 500).endpoint(Mode.USB_ONLY) { open(opens.incrementAndGet()) }
    return ProjectionSession(endpoint, object : Listener {
        override fun onEvent(event: Event) { events += event }
        override fun onStream(output: Output) { outputs?.add(output) }
    }, retries).start()
}

private fun playing(kind: TransportKind = TransportKind.USB_AOA, fixtures: MutableList<FakeTransport>, after: (FakeTransport) -> Unit = {}) : Transport {
    val fake = FakeTransport(kind)
    fixtures += fake
    return object : Transport by fake {
        override fun start(sink: (Int, ByteArray) -> Unit, onWritten: (Int, ByteArray) -> Unit, onClosed: (String) -> Unit) {
            fake.start(sink, onWritten, onClosed)
            fake.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
            fake.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
            fake.cmd(MsgType.VIDEO_ENCODER_START)
            after(fake)
        }
    }
}

private fun partH(): Int {
    val events = CopyOnWriteArrayList<Event>()
    val opens = AtomicInteger()
    val t0 = now()
    val s = sdkSession({ opens.incrementAndGet(); throw IOException("Too many open files") }, retries = 3, events = events)
    check(s.awaitClosed(10_000)) { "exhaustion did not end" }
    val ms = (now() - t0) / 1_000_000
    check(s.state.reason == Reason.LOST && s.state.attempt == 4 && opens.get() == 4) { "ended ${s.state}" }
    check(events.count { it.phase == Phase.RETRYING } == 3)
    println("QA-25 H resource exhaustion on every open: 4 attempts (3 retries, backoff 250/500/1000 ms), ended LOST after $ms ms")
    return 1
}

private fun partI(): Int {
    val events = CopyOnWriteArrayList<Event>()
    val fixtures = CopyOnWriteArrayList<FakeTransport>()
    val s = sdkSession({ n ->
        if (n == 1) playing(fixtures = fixtures) { it.fail("cable pulled") }
        else throw SecurityException("permission revoked")
    }, retries = 4, events = events)
    check(s.awaitClosed(5_000))
    check(s.state.reason == Reason.DENIED && s.state.attempt == 2) { "ended ${s.state}" }
    check(fixtures.all { it.closed })
    println("QA-25 I permission revoked after a lost link: retried once, then ended DENIED at attempt 2 without more retries")
    return 1
}

private fun partJ(): Int {
    val events = CopyOnWriteArrayList<Event>()
    val outputs = CopyOnWriteArrayList<Output>()
    val fixtures = CopyOnWriteArrayList<FakeTransport>()
    val s = sdkSession({ playing(fixtures = fixtures) }, retries = 2, events = events, outputs = outputs)
    until(5_000, "playing") { outputs.isNotEmpty() }
    check(outputs[0].video(CSD + frame(1, true), 0, true))
    s.captureFailed() // as ScreenCapture reports an encoder that failed
    check(s.awaitClosed(3_000))
    check(s.state.reason == Reason.ERROR && events.none { it.phase == Phase.RETRYING }) { "ended ${s.state}" }
    check(fixtures.all { it.closed } && outputs.none { it.active || it.video(frame(2, false), 33_000, false) })
    println("QA-25 J codec failure while playing: ended ERROR without retrying, transport closed, output refused")
    return 1
}

fun main() {
    Thread.setDefaultUncaughtExceptionHandler { t, e -> uncaught.incrementAndGet(); System.err.println("uncaught on ${t.name}: $e") }
    println("QA-25 criteria: after each fault either bounded recovery (the session stays up and later data arrives " +
        "exactly) or a clean terminal state (ends within its bound with the right reason, everything closed); no uncaught exception")
    var n = 0
    for (part in listOf(::partA, ::partB, ::partC, ::partD, ::partE, ::partF, ::partG, ::partH, ::partI, ::partJ)) n += part()
    Thread.sleep(200)
    check(uncaught.get() == 0) { "${uncaught.get()} uncaught exceptions" }
    println("QA-25 PASS: $n/10 fault classes, 0 uncaught exceptions")
    println("QA-25 LIMITATION: loopback TCP stream with a byte-level fault proxy, scripted transports for the route faults; " +
        "codec failure is the capture side's report, not a real MediaCodec; resource exhaustion simulated by the route; " +
        "the six-socket wireless transport is not proxied; no physical device")
}
