import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/*
 * QA-18 audio integrity. The CarLife wire carries PCM only (no AAC), so every check is byte-exact.
 *  A. Formats: MEDIA stereo at 8, 16, 22.05, 32, 44.1 and 48 kHz; TTS and VR mono at 8 and 16 kHz. A signal with
 *     silence, a sine, full-scale clipping extremes and seeded noise, in buffers of random frame-aligned sizes plus
 *     one large buffer that must be split. INIT fields, exact PCM, packet size and alignment, timestamps, STOP.
 *  B. Head unit profiles: small packets (Mazda), recommended music rates (Pioneer 22.05 kHz, Hyundai CN7 32 kHz).
 *  C. Content encryption: every encrypted DATA packet decrypts on its own to the exact PCM; nothing before the key.
 *  D. Back-pressure: a head unit that stops reading. A buffer is either delivered whole or refused whole: the head
 *     unit must receive exactly the accepted buffers, without a partial buffer.
 *  E. Pause and resume: message order and exact PCM across MEDIA_PAUSE / MEDIA_RESUME_PLAY.
 * Loopback TCP through the production StreamTransport; the head unit side uses the production FrameParser.
 */

private object Criteria {
    const val MEDIA_PACKET = 100 * 1024 // engine limit for MEDIA_DATA
    const val VOICE_PACKET = 50 * 1024  // engine limit for TTS_DATA / VR_DATA
    const val SMALL_PACKET = 15_000     // small-packet head units (Mazda 20622111, Bon-Auto 20362105)
    const val CLOCK_SKEW_MS = 5_000L    // DATA timestamps are wall-clock milliseconds
}

private fun now() = System.nanoTime()

private fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
    val end = now() + timeoutMs * 1_000_000
    while (!cond()) {
        check(now() < end) { "timeout waiting for $what" }
        Thread.sleep(2)
    }
}

private class Msg(val channel: Int, val type: Int, val time: Long, val data: ByteArray)

private class HeadUnit(val socket: Socket) {
    private val msgs = ArrayList<Msg>()
    @Volatile var reading = true
    @Volatile var key: SecretKeySpec? = null
    private val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val parser = FrameParser()

    init {
        Thread({
            val buf = ByteArray(8192)
            try {
                while (true) {
                    if (!reading) { Thread.sleep(2); continue }
                    val n = socket.getInputStream().read(buf)
                    if (n < 0) break
                    parser.feed(buf, 0, n) { ch, inner -> onMessage(ch, inner) }
                }
            } catch (_: Exception) {
            }
        }, "qa18-head-unit").apply { isDaemon = true; start() }
    }

    private fun onMessage(ch: Int, inner: ByteArray) {
        if (ch == Channel.CMD) {
            val c = Wire.parseCmd(inner) ?: return
            when (c.type) {
                MsgType.MD_RSA_PUBLIC_KEY_REQUEST -> cmd(MsgType.HU_RSA_PUBLIC_KEY_RESPONSE,
                    PbWriter().string(1, Base64.getEncoder().encodeToString(rsa.public.encoded)).toByteArray())
                MsgType.MD_AES_KEY_SEND_REQUEST -> {
                    val wrapped = PbReader.str(PbReader.parse(c.body)!!, 1)!!
                    val raw = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, rsa.private) }
                        .doFinal(Base64.getDecoder().decode(wrapped))
                    key = SecretKeySpec(raw, "AES")
                    cmd(MsgType.HU_AES_REC_RESPONSE)
                }
            }
            return
        }
        if (ch != Channel.MEDIA && ch != Channel.TTS && ch != Channel.VR) return
        val m = checkNotNull(Wire.parseData(inner))
        synchronized(this) { msgs += Msg(ch, m.type, m.timestamp.toLong() and 0xFFFFFFFFL, m.data) }
    }

    fun messages(channel: Int) = synchronized(this) { msgs.filter { it.channel == channel } }
    fun clear() = synchronized(this) { msgs.clear() }

    fun cmd(type: Int, body: ByteArray? = null) = synchronized(socket) {
        for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) socket.getOutputStream().write(part)
        socket.getOutputStream().flush()
    }
}

private class Link(encryption: Boolean = false, info: ByteArray? = null, channel: String = "12345678") : AutoCloseable {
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
    val s = CarLifeSession(transport, SessionConfig(DeviceInfo(), contentEncryption = encryption, startFallback = false), l)

    init {
        s.start()
        hu.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0")
        info?.let { hu.cmd(MsgType.HU_INFO, it) }
        hu.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic(channel))
        l.await("identified")
        if (encryption) {
            hu.cmd(MsgType.HU_FEATURE_CONFIG_RESPONSE, HuMsgs.features(FeatureConfig.CONTENT_ENCRYPTION to 1))
            l.await("encryption", 10_000)
        }
    }

    override fun close() {
        s.close()
        runCatching { hu.socket.close() }
        runCatching { server.close() }
    }
}

private class Format(val stream: AudioStream, val rate: Int, val channels: Int) {
    val frameBytes = channels * 2
    override fun toString() = "${stream.name} ${rate / 1000.0} kHz ${if (channels == 1) "mono" else "stereo"}"
}

/** 3 s: 0.5 s silence, 1 s sine at -6 dBFS, 0.5 s full-scale square (+32767 / -32768), 1 s seeded noise. */
private fun signal(f: Format, seed: Int): ByteArray {
    val random = Random(seed)
    val frames = f.rate * 3
    val out = ByteArray(frames * f.frameBytes)
    var o = 0
    for (i in 0 until frames) {
        val t = i.toDouble() / f.rate
        for (c in 0 until f.channels) {
            val v = when {
                t < 0.5 -> 0
                t < 1.5 -> (16384 * Math.sin(2 * Math.PI * (440.0 + 220 * c) * t)).toInt()
                t < 2.0 -> if ((i / 8) % 2 == 0) Short.MAX_VALUE.toInt() else Short.MIN_VALUE.toInt()
                else -> random.nextInt(-32768, 32768)
            }
            out[o++] = v.toByte()
            out[o++] = (v shr 8).toByte()
        }
    }
    return out
}

/** Frame-aligned buffers of random size (1 frame to 12,000 frames), and one of 250 KiB that the session must split. */
private fun chunks(pcm: ByteArray, f: Format, seed: Int): List<ByteArray> {
    val random = Random(seed)
    val out = ArrayList<ByteArray>()
    var off = 0
    var big = false
    while (off < pcm.size) {
        val size = if (!big && off > pcm.size / 3) { big = true; 250 * 1024 / f.frameBytes * f.frameBytes }
            else random.nextInt(1, 12_001) * f.frameBytes
        val end = minOf(pcm.size, off + size)
        out += pcm.copyOfRange(off, end)
        off = end
    }
    check(big)
    return out
}

private fun initFields(body: ByteArray): Triple<Int, Int, Int> {
    val p = checkNotNull(PbReader.parse(body))
    return Triple(checkNotNull(PbReader.int(p, 1)), checkNotNull(PbReader.int(p, 2)), checkNotNull(PbReader.int(p, 3)))
}

/**
 * Sends one INIT, the chunks and STOP, waits for STOP, and checks the stream on [channel]. [decrypt] turns a DATA body
 * back into PCM. Returns the DATA message count.
 */
private fun playAndCheck(link: Link, f: Format, pcm: ByteArray, limit: Int, decrypt: (ByteArray) -> ByteArray = { it }): Int {
    link.hu.clear()
    val start = System.currentTimeMillis()
    check(link.s.audioInit(f.stream, f.rate, f.channels))
    for (c in chunks(pcm, f, f.rate + f.channels)) {
        val deadline = now() + 10_000_000_000L
        while (!link.s.audioData(f.stream, c)) { check(now() < deadline) { "audio refused" }; Thread.sleep(1) }
    }
    check(link.s.audioData(f.stream, ByteArray(0))) // empty buffer: accepted, nothing sent
    check(link.s.audioStop(f.stream))
    val end = System.currentTimeMillis()
    val ch = f.stream.channel
    waitFor("$f STOP") { link.hu.messages(ch).any { it.type == f.stream.stopType } }
    val msgs = link.hu.messages(ch)
    check(msgs.first().type == f.stream.initType && msgs.last().type == f.stream.stopType) { "$f: order" }
    check(msgs.count { it.type == f.stream.initType } == 1 && msgs.count { it.type == f.stream.stopType } == 1)
    check(initFields(msgs.first().data) == Triple(f.rate, f.channels, 16)) { "$f: INIT fields" }
    check(msgs.first().time == 0L && msgs.last().time == 0L && msgs.last().data.isEmpty()) { "$f: INIT/STOP" }
    val data = msgs.subList(1, msgs.size - 1)
    check(data.all { it.type == f.stream.dataType }) { "$f: unexpected message type" }
    var lastTime = 0L
    val received = ByteArrayOutputStream()
    for (m in data) {
        check(m.data.size <= limit) { "$f: DATA of ${m.data.size} B above $limit B" }
        val plain = decrypt(m.data)
        check(plain.isNotEmpty() && plain.size % f.frameBytes == 0) { "$f: DATA of ${plain.size} B splits a sample frame" }
        check(m.time >= lastTime) { "$f: timestamps go back" }
        check(m.time in ((start - Criteria.CLOCK_SKEW_MS) and 0xFFFFFFFFL)..((end + Criteria.CLOCK_SKEW_MS) and 0xFFFFFFFFL)) { "$f: timestamp" }
        lastTime = m.time
        received.write(plain)
    }
    check(received.toByteArray().contentEquals(pcm)) { "$f: PCM differs" }
    return data.size
}

private val formats = listOf(
    Format(AudioStream.MEDIA, 8_000, 2), Format(AudioStream.MEDIA, 16_000, 2), Format(AudioStream.MEDIA, 22_050, 2),
    Format(AudioStream.MEDIA, 32_000, 2), Format(AudioStream.MEDIA, 44_100, 2), Format(AudioStream.MEDIA, 48_000, 2),
    Format(AudioStream.TTS, 8_000, 1), Format(AudioStream.TTS, 16_000, 1),
    Format(AudioStream.VR, 8_000, 1), Format(AudioStream.VR, 16_000, 1),
)

private fun limitOf(f: Format) = if (f.stream == AudioStream.MEDIA) Criteria.MEDIA_PACKET else Criteria.VOICE_PACKET

private fun partA(): Int {
    var n = 0
    Link().use { link ->
        for (f in formats) {
            val pcm = signal(f, f.rate)
            val packets = playAndCheck(link, f, pcm, limitOf(f))
            println("QA-18 A $f: ${pcm.size} B exact in $packets DATA messages (max ${limitOf(f) / 1024} KiB, frame-aligned); silence, -6 dBFS sine, full-scale +32767/-32768 and noise intact")
            n++
        }
    }
    return n
}

private fun partB(): Int {
    var n = 0
    Link(channel = "20622111").use { link ->
        val f = Format(AudioStream.MEDIA, 48_000, 2)
        check(link.s.profile.maxVideoPacket == Criteria.SMALL_PACKET)
        val packets = playAndCheck(link, f, signal(f, 7), Criteria.SMALL_PACKET)
        println("QA-18 B Mazda 20622111: $f exact in $packets DATA messages of at most ${Criteria.SMALL_PACKET} B")
        n++
    }
    for ((name, info, rate) in listOf(
        Triple("Pioneer RM56E8B", HuMsgs.huInfo(manufacturer = "Pioneer", model = "RM56E8B"), 22_050),
        Triple("Hyundai CN7", HuMsgs.huInfo(product = "wp_cn7cpe_cn"), 32_000),
    )) {
        Link(info = info).use { link ->
            check(link.s.profile.musicSampleRate == rate) { "$name: recommended music rate" }
            val f = Format(AudioStream.MEDIA, rate, 2)
            val packets = playAndCheck(link, f, signal(f, rate), Criteria.MEDIA_PACKET)
            println("QA-18 B $name: recommended music rate $rate Hz, $f exact in $packets DATA messages")
            n++
        }
    }
    Link().use { link -> check(link.s.profile.musicSampleRate == null) }
    return n
}

private fun partC(): Int {
    Link(encryption = true).use { link ->
        val key = checkNotNull(link.hu.key)
        fun aes(b: ByteArray) = Cipher.getInstance("AES/ECB/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, key) }.doFinal(b)
        val results = ArrayList<String>()
        for (f in listOf(Format(AudioStream.MEDIA, 48_000, 2), Format(AudioStream.TTS, 16_000, 1), Format(AudioStream.VR, 16_000, 1))) {
            // Baidu encrypts MEDIA_DATA and TTS_DATA; VR_DATA, INIT and STOP stay plaintext.
            val encrypted = f.stream != AudioStream.VR
            val packets = playAndCheck(link, f, signal(f, 11 + f.rate), limitOf(f), if (encrypted) ::aes else { b -> b })
            results += "$f ${if (encrypted) "encrypted" else "plaintext (as Baidu)"} $packets"
        }
        println("QA-18 C content encryption: every DATA packet decrypts on its own to the exact PCM: ${results.joinToString("; ")}")
    }
    // Before the key arrives no audio leaves the phone.
    // A session that negotiates encryption but never gets the key.
    val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1) }
    val phone = Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)) }
    val raw = server.accept()
    val l = RecordingListener()
    val s = CarLifeSession(StreamTransport.fromSocket(phone), SessionConfig(DeviceInfo(), startFallback = false), l)
    try {
        s.start()
        fun cmd(type: Int, body: ByteArray? = null) {
            for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) raw.getOutputStream().write(part)
        }
        cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0)); l.await("connected 2.0")
        cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic("12345678")); l.await("identified")
        cmd(MsgType.HU_FEATURE_CONFIG_RESPONSE, HuMsgs.features(FeatureConfig.CONTENT_ENCRYPTION to 1))
        Thread.sleep(200)
        check(!s.audioData(AudioStream.MEDIA, ByteArray(4096))) { "PCM accepted before the content key" }
        check(!s.audioData(AudioStream.TTS, ByteArray(250 * 1024))) { "PCM accepted before the content key" }
    } finally { s.close(); raw.close(); server.close() }
    println("QA-18 C before the content key: MEDIA and TTS PCM refused")
    return 1
}

private fun partD(): Int {
    Link().use { link ->
        val f = Format(AudioStream.MEDIA, 48_000, 2)
        link.hu.clear()
        check(link.s.audioInit(f.stream, f.rate, f.channels))
        waitFor("INIT") { link.hu.messages(Channel.MEDIA).isNotEmpty() }
        link.hu.reading = false
        val random = Random(18)
        val accepted = ByteArrayOutputStream()
        var refused = 0
        var refusedBig = 0
        var acceptedBig = 0
        // Small buffers fill the queue towards its limit, then a mix of small and split (250 KiB) buffers runs into it.
        for (i in 0 until 400) {
            val big = i >= 150 && i % 3 == 0
            val buf = random.nextBytes(if (big) 250 * 1024 else random.nextInt(1, 2_000) * 4)
            if (link.s.audioData(f.stream, buf)) { accepted.write(buf); if (big) acceptedBig++ } else { refused++; if (big) refusedBig++ }
        }
        check(refused > 0) { "the queue never filled" }
        check(link.s.audioStop(f.stream))
        link.hu.reading = true
        waitFor("STOP", 60_000) { link.hu.messages(Channel.MEDIA).any { it.type == f.stream.stopType } }
        val received = ByteArrayOutputStream()
        link.hu.messages(Channel.MEDIA).filter { it.type == f.stream.dataType }.forEach { received.write(it.data) }
        val exp = accepted.toByteArray()
        val got = received.toByteArray()
        println("QA-18 D head unit stopped reading: 400 buffers, ${400 - refused} accepted ($acceptedBig split), $refused refused ($refusedBig split); accepted ${exp.size} B, received ${got.size} B")
        check(got.contentEquals(exp)) { "the head unit did not receive exactly the accepted buffers (${got.size - exp.size} B extra)" }
    }
    return 1
}

private fun partE(): Int {
    Link().use { link ->
        val f = Format(AudioStream.MEDIA, 44_100, 2)
        val pcm = signal(f, 5)
        val half = pcm.size / 2 / 4 * 4
        link.hu.clear()
        check(link.s.audioInit(f.stream, f.rate, f.channels))
        check(link.s.audioData(f.stream, pcm.copyOfRange(0, half)))
        check(link.s.mediaPause())
        check(link.s.mediaResume())
        check(link.s.audioData(f.stream, pcm.copyOfRange(half, pcm.size)))
        check(link.s.audioStop(f.stream))
        waitFor("STOP") { link.hu.messages(Channel.MEDIA).any { it.type == MsgType.MEDIA_STOP } }
        val msgs = link.hu.messages(Channel.MEDIA)
        val order = msgs.map { it.type }.fold(ArrayList<Int>()) { a, t -> if (a.lastOrNull() != t) a += t; a }
        check(order == listOf(MsgType.MEDIA_INIT, MsgType.MEDIA_DATA, MsgType.MEDIA_PAUSE, MsgType.MEDIA_RESUME_PLAY, MsgType.MEDIA_DATA, MsgType.MEDIA_STOP)) { "order $order" }
        val received = ByteArrayOutputStream()
        msgs.filter { it.type == MsgType.MEDIA_DATA }.forEach { received.write(it.data) }
        check(received.toByteArray().contentEquals(pcm))
        check(msgs.filter { it.type == MsgType.MEDIA_PAUSE || it.type == MsgType.MEDIA_RESUME_PLAY }.all { it.data.isEmpty() && it.time == 0L })
        println("QA-18 E pause/resume: INIT, DATA, PAUSE, RESUME_PLAY, DATA, STOP in order; ${pcm.size} B exact")
    }
    return 1
}

fun main() {
    println("QA-18 criteria: PCM byte-exact per stream; INIT = rate/channels/16 bit; DATA <= ${Criteria.MEDIA_PACKET / 1024} KiB (MEDIA) / ${Criteria.VOICE_PACKET / 1024} KiB (TTS, VR) / ${Criteria.SMALL_PACKET} B (small-packet head units), whole sample frames, wall-clock timestamps never going back; INIT/STOP/PAUSE/RESUME timestamp 0 and empty where defined; a buffer is delivered whole or refused whole")
    val a = partA()
    val b = partB()
    val c = partC()
    val d = partD()
    val e = partE()
    check(a == 10 && b == 3 && c == 1 && d == 1 && e == 1)
    println("QA-18 PASS: 10 formats, 3 head unit profiles, 1 encryption, 1 back-pressure, 1 pause/resume")
    println("QA-18 LIMITATION: PCM 16-bit only on the wire (AAC is not part of the CarLife audio channels, so AAC comparison is N/A); loopback link; head unit playback, resampling and mixing are not covered")
}
