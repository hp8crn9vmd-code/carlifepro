package carlife.phone.transport

/** How the channels lie on the wire. */
enum class TransportKind(
    val label: String,
    /** One byte stream with outer headers `[channel u32][length u32]`. */
    val outerHeader: Boolean,
) {
    /** USB Android Open Accessory: the phone is the accessory end of the head unit's USB host. */
    USB_AOA("usb-aoa", true),
    /** One TCP stream with outer headers (for example a PC head unit emulator through `adb reverse`). */
    TCP_STREAM("tcp-stream", true),
    /** Baidu's wireless CarLife: six TCP sockets, one per channel, no outer header; the head unit connects. */
    WIFI_TCP6("tcp6", false),
}

/**
 * A CarLife link at the level of "channel + inner message" (inner = 8- or 12-byte inner header + body).
 * The session does not know how the channels lie on the wire.
 */
interface Transport {
    val kind: TransportKind

    /** For logs: the accessory, or the head unit's address. */
    val label: String

    /**
     * Starts reading and writing. Calls of [sink] are serialized (one thread at a time); so are calls of [onWritten].
     * [onClosed] is called at most once, and only when the link fails, not after [close].
     */
    fun start(
        sink: (channel: Int, inner: ByteArray) -> Unit,
        onWritten: (channel: Int, inner: ByteArray) -> Unit,
        onClosed: (reason: String) -> Unit,
    )

    /** Queues an inner message without blocking. */
    fun send(channel: Int, inner: ByteArray)

    /**
     * Write as Baidu's phone app does: the outer header as one write and the whole inner message as another
     * (Mobis CCNC). Only meaningful with outer headers; other transports ignore it.
     */
    fun setWholeWrites(on: Boolean) {}

    /** Closes everything and wakes the threads. Idempotent; does not call onClosed. */
    fun close()

    /** Bytes received from the head unit. */
    val rxBytes: Long

    /** Messages waiting in the queue that holds [channel] (a stream has one queue for all channels). */
    fun queueSize(channel: Int): Int

    /** Removes queued, unwritten inner messages of [channel] (never VIDEO) for which [predicate] holds. */
    fun dropQueued(channel: Int, predicate: (ByteArray) -> Boolean): Int = 0

    /**
     * Removes every VIDEO message still waiting in the queue (not the one being written) and returns how many. The
     * head unit paused, (re)started or reset its decoder: what was encoded before can no longer be shown and would
     * reach the decoder ahead of the next key frame. The age of the message being written starts again.
     */
    fun dropQueuedVideo(): Int = 0

    /** Video waiting to be written, including the frame currently being written. */
    val queuedVideoBytes: Long
    val queuedVideoFrames: Int

    /** Age of the video write in progress, zero when none. A large value means the head unit stopped reading. */
    val videoWriteAgeMs: Long get() = 0L

    /** Measured video drain rate in bytes per second (0 = not measured yet). */
    val drainBytesPerSec: Double get() = 0.0

    /** How long the oldest queued (or in-progress) video frame has waited, zero when none. */
    val oldestVideoAgeMs: Long get() = 0L

    /** Share of the last measurement window the link spent writing (0..1; 0 = not measured). Near 1 = saturated. */
    val linkBusy: Double get() = 0.0

    /** Times the inbound stream lost its framing and regained it. */
    val framingLost: Int get() = 0
    val framingRecovered: Int get() = 0
}

/** Enqueue times of the video frames a transport holds, oldest first (frames leave in FIFO order). */
class VideoAges(private val clock: () -> Long) {
    private val times = ArrayDeque<Long>()

    @Synchronized
    fun enqueued() {
        times.addLast(clock())
    }

    @Synchronized
    fun written() {
        times.removeFirstOrNull()
    }

    /**
     * [n] queued frames left without being written; they are the newest ones (FIFO). The frame still being written
     * belongs to the picture the head unit stopped or restarted: its age starts again now, so a new key frame is not
     * refused as a backlog for the time the head unit spent switching (QA-22 D).
     */
    @Synchronized
    fun dropped(n: Int) {
        repeat(n) { times.removeLastOrNull() }
        if (times.isNotEmpty()) {
            val now = clock()
            repeat(times.size) { times.addLast(maxOf(times.removeFirst(), now)) }
        }
    }

    @Synchronized
    fun oldestMs(): Long = times.firstOrNull()?.let { (clock() - it).coerceAtLeast(0) } ?: 0L
}

/** Measures how fast video leaves the transport: bytes of video per second of busy write time, smoothed. */
class DrainMeter(private val windowMs: Long = 1000L) {
    /** Bytes per second, 0 = not measured yet. */
    @Volatile var bytesPerSec = 0.0
        private set

    /** Share of the last window spent in writes (0..1), 0 until a window completes. */
    @Volatile var busyFraction = 0.0
        private set

    private var winStartMs = NEVER
    private var winVideoBytes = 0L
    private var winBusyNs = 0L

    @Synchronized
    fun onWrite(nowMs: Long, video: Boolean, bytes: Int, durationNs: Long) {
        if (winStartMs == NEVER) winStartMs = nowMs
        if (video) winVideoBytes += bytes
        winBusyNs += durationNs
        if (nowMs - winStartMs < windowMs) return
        busyFraction = (winBusyNs / ((nowMs - winStartMs) * 1e6)).coerceIn(0.0, 1.0)
        if (winVideoBytes > 0 && winBusyNs >= MIN_BUSY_NS) {
            val sample = winVideoBytes * 1e9 / winBusyNs
            val old = bytesPerSec
            // A drop is taken at once (the head unit slowed down: the queue limit must shrink now, not after several
            // windows); a rise is smoothed so one fast window does not admit a long backlog.
            bytesPerSec = if (old <= 0 || sample < old) sample else ALPHA * sample + (1 - ALPHA) * old
        }
        winStartMs = nowMs
        winVideoBytes = 0
        winBusyNs = 0
    }

    private companion object {
        const val ALPHA = 0.5
        /** Almost no writes in the window: the estimate would be noise, keep the previous one. */
        const val MIN_BUSY_NS = 50_000_000L
        const val NEVER = Long.MIN_VALUE
    }
}

/** Monotonic milliseconds. */
internal fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
