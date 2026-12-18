package carlife.phone.session

import carlife.phone.protocol.BtPairInfo
import carlife.phone.protocol.Channel
import carlife.phone.protocol.CmdMsg
import carlife.phone.protocol.DataMsg
import carlife.phone.protocol.FeatureConfig
import carlife.phone.protocol.Msgs
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.PbWriter
import carlife.phone.protocol.Telemetry
import carlife.phone.protocol.TouchEvent
import carlife.phone.protocol.Wire
import carlife.phone.transport.Transport
import carlife.phone.transport.TransportKind
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.fail

/** An in-memory transport: records what the session sends and injects what a head unit would send. */
class FakeTransport(override val kind: TransportKind = TransportKind.USB_AOA) : Transport {
    override val label = "fake"

    class Sent(val channel: Int, val inner: ByteArray) {
        val cmd: CmdMsg? get() = if (Channel.isCmdStyle(channel)) Wire.parseCmd(inner) else null
        val data: DataMsg? get() = if (Channel.isCmdStyle(channel)) null else Wire.parseData(inner)
        val type: Int get() = Wire.typeOf(channel, inner) ?: -1
    }

    private val sent: MutableList<Sent> = Collections.synchronizedList(ArrayList())
    private var sink: ((Int, ByteArray) -> Unit)? = null
    private var written: ((Int, ByteArray) -> Unit)? = null
    private var closedCallback: ((String) -> Unit)? = null

    @Volatile var closed = false
        private set
    @Volatile var wholeWrites = false
        private set
    @Volatile var queuedVideo = 0
    @Volatile var queuedAudio = 0
    @Volatile var writeAgeMs = 0L
    /** Calls of [dropQueuedVideo]; the fake queues nothing, so there is nothing to drop. */
    @Volatile var videoDrops = 0
    private val rx = AtomicLong()

    override fun start(
        sink: (channel: Int, inner: ByteArray) -> Unit,
        onWritten: (channel: Int, inner: ByteArray) -> Unit,
        onClosed: (reason: String) -> Unit,
    ) {
        this.sink = sink
        written = onWritten
        closedCallback = onClosed
    }

    override fun send(channel: Int, inner: ByteArray) {
        if (closed) return
        sent += Sent(channel, inner)
        written?.invoke(channel, inner)
    }

    override fun setWholeWrites(on: Boolean) {
        wholeWrites = on
    }

    override fun dropQueuedVideo(): Int {
        videoDrops++
        return 0
    }

    override fun close() {
        closed = true
    }

    override val rxBytes: Long get() = rx.get()
    override fun queueSize(channel: Int): Int = if (channel == Channel.VIDEO) 0 else queuedAudio
    override val queuedVideoBytes: Long get() = 0L
    override val queuedVideoFrames: Int get() = queuedVideo
    override val videoWriteAgeMs: Long get() = writeAgeMs

    // ---- head unit side ----

    @Synchronized
    fun receive(channel: Int, inner: ByteArray) {
        rx.addAndGet(inner.size.toLong())
        checkNotNull(sink) { "transport not started" }.invoke(channel, inner)
    }

    fun cmd(type: Int, body: ByteArray? = null) = receive(Channel.CMD, Wire.cmdInner(type, body))

    fun fail(reason: String) = closedCallback!!.invoke(reason)

    fun all(): List<Sent> = synchronized(sent) { sent.toList() }

    fun clear() = sent.clear()

    /** CMD messages sent so far, in order. */
    fun cmds(): List<CmdMsg> = all().mapNotNull { if (it.channel == Channel.CMD) it.cmd else null }

    fun cmdTypes(): List<Int> = cmds().map { it.type }

    fun on(channel: Int): List<Sent> = all().filter { it.channel == channel }

    /** Waits until a CMD of [type] has been sent; returns the last one. */
    fun awaitCmd(type: Int, timeoutMs: Long = 3000): CmdMsg {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            cmds().lastOrNull { it.type == type }?.let { return it }
            Thread.sleep(5)
        }
        fail("no ${MsgType.name(type)} within $timeoutMs ms; sent: ${cmdTypes().map { MsgType.name(it) }}")
        error("unreachable")
    }

    /** Waits until [predicate] holds for the messages sent so far. */
    fun await(timeoutMs: Long = 3000, what: String = "condition", predicate: (List<Sent>) -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (predicate(all())) return
            Thread.sleep(5)
        }
        fail("$what not met within $timeoutMs ms")
    }
}

/** Records listener calls as short strings, plus the values tests look at. */
class RecordingListener : SessionListener {
    val events: MutableList<String> = Collections.synchronizedList(ArrayList())
    val touches: MutableList<TouchEvent> = Collections.synchronizedList(ArrayList())
    val mic: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
    val ceilings: MutableList<Int> = Collections.synchronizedList(ArrayList())
    @Volatile var videoConfig: VideoConfig? = null
    @Volatile var musicAnswer: Boolean? = null
    @Volatile var theme: Int? = null
    @Volatile var bluetooth: PhoneBluetooth? = null
    @Volatile var closedReason: String? = null
    @Volatile var closedByHeadUnit: Boolean? = null
    @Volatile var features: FeatureConfig? = null

    fun has(event: String) = synchronized(events) { event in events }
    fun count(event: String) = synchronized(events) { events.count { it == event } }

    fun await(event: String, timeoutMs: Long = 3000) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (has(event)) return
            Thread.sleep(5)
        }
        fail("no '$event' within $timeoutMs ms; events: ${synchronized(events) { events.toList() }}")
    }

    override fun onConnected(major: Int, minor: Int) { events += "connected $major.$minor" }
    override fun onHeadUnitIdentified(profile: HeadUnitProfile) { events += "identified" }
    override fun onFeatureConfig(config: FeatureConfig) { features = config; events += "features" }
    override fun onAuthenticationResult(ok: Boolean?) { events += "auth $ok" }
    override fun onEncryptionActive() { events += "encryption" }
    override fun onClosed(reason: String, byHeadUnit: Boolean) {
        closedReason = reason
        closedByHeadUnit = byHeadUnit
        events += "closed"
    }
    override fun onVideoConfig(config: VideoConfig) { videoConfig = config; events += "video config" }
    override fun onVideoStart() { events += "video start" }
    override fun onVideoPause() { events += "video pause" }
    override fun onKeyFrameRequest() { events += "key frame" }
    override fun onFrameRateChange(fps: Int) { events += "fps $fps" }
    override fun onBitrateCeiling(bitrate: Int, reason: String) { ceilings += bitrate; events += "ceiling $bitrate" }
    override fun onLinkBitrate(bitrate: Int) { events += "link $bitrate" }
    override fun onVideoStall(stalled: Boolean) { events += "stall $stalled" }
    override fun onTouch(event: TouchEvent) { touches += event }
    override fun onHardKey(code: Int) { events += "key $code" }
    override fun onMicData(pcm: ByteArray) { mic += pcm }
    override fun onVoiceKey() { events += "voice key" }
    override fun onMusicControl(status: Int): Boolean? { events += "music control $status"; return musicAnswer }
    override fun onModuleControl(module: Int, status: Int) { events += "module $module=$status" }
    override fun onPauseMedia() { events += "pause media" }
    override fun onLaunchMode(type: Int) { events += "launch ${MsgType.name(type)}" }
    override fun onSubscriptionChanged(navigation: Boolean, music: Boolean) { events += "subscription $navigation $music" }
    override fun onThemeChange(mode: Int) { events += "theme $mode" }
    override fun themeMode(): Int? = theme
    override fun onVehicleForeground(foreground: Boolean) { events += "vehicle foreground $foreground" }
    override fun onBtHfpIndication(state: Int) { events += "hfp indication $state" }
    override fun onBtHfpConnection(state: Int) { events += "hfp connection $state" }
    override fun onBtPairInfo(info: BtPairInfo) { events += "bt pair ${info.address}" }
    override fun phoneBluetooth(): PhoneBluetooth? = bluetooth
    override fun onCarGps(gps: Telemetry.Gps) { events += "gps" }
    override fun onCarSpeed(speedRaw: Long) { events += "speed $speedRaw" }
    override fun onGear(gear: Telemetry.Gear) { events += "gear ${gear.label}" }
    override fun onCommand(type: Int, body: ByteArray) { events += "command ${MsgType.name(type)}" }
}

/** Bodies a head unit sends. */
object HuMsgs {
    fun statistic(channel: String) = PbWriter().string(1, "test").string(2, "2.0").int32(3, 1).string(4, channel).toByteArray()

    fun huInfo(manufacturer: String = "", model: String = "", board: String = "", product: String = ""): ByteArray {
        val w = PbWriter().string(1, "Linux")
        if (board.isNotEmpty()) w.string(2, board)
        if (manufacturer.isNotEmpty()) w.string(13, manufacturer)
        if (model.isNotEmpty()) w.string(14, model)
        if (product.isNotEmpty()) w.string(15, product)
        return w.toByteArray()
    }

    fun features(vararg items: Pair<String, Int>): ByteArray {
        val w = PbWriter().int32(1, items.size)
        for ((k, v) in items) w.bytes(2, PbWriter().string(1, k).int32(2, v).toByteArray())
        return w.toByteArray()
    }

    fun subscribe(vararg ids: Int): ByteArray {
        val w = PbWriter().int32(1, ids.size)
        for (id in ids) w.bytes(2, PbWriter().int32(1, id).toByteArray())
        return w.toByteArray()
    }

    fun moduleControl(module: Int, status: Int) = PbWriter().int32(1, module).int32(2, status).toByteArray()

    fun version(major: Int, minor: Int) = Msgs.protocolVersion(major, minor)
}
