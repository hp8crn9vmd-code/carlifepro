package carlife.phone.video

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Limit of the outbound video queue. A head unit that reads slower than the encoder writes would otherwise collect
 * seconds of delay; frames that do not fit are dropped and the stream waits for the next key frame.
 */
object VideoQueueLimit {
    const val MAX_FRAMES = 30
    const val MAX_BACKLOG_MS = 500L

    /** Byte limit while the drain rate is not measured yet. */
    const val UNMEASURED_MAX_BYTES = 512 * 1024L

    /** Lowest byte limit: with a very slow drain one key frame alone must not count as an overflow. */
    const val MIN_BYTES = 64 * 1024L

    /** Backlog of the queue in milliseconds; 0 while the drain rate is unknown. */
    fun backlogMs(queueBytes: Long, drainBytesPerSec: Double): Long =
        if (drainBytesPerSec > 0) (queueBytes * 1000 / drainBytesPerSec).toLong() else 0L

    /**
     * The queue is full: more than [MAX_FRAMES] frames, more bytes than ~[MAX_BACKLOG_MS] of drain or (with
     * `oldestAgeMs`) a queued frame that has already waited longer than [MAX_BACKLOG_MS]. The new frame
     * does not count, so an empty queue always takes a frame (a 160 KB key frame included).
     */
    fun overflow(queueFrames: Int, queueBytes: Long, drainBytesPerSec: Double, oldestAgeMs: Long): Boolean =
        oldestAgeMs > MAX_BACKLOG_MS || overflow(queueFrames, queueBytes, drainBytesPerSec)

    fun overflow(queueFrames: Int, queueBytes: Long, drainBytesPerSec: Double): Boolean {
        if (queueFrames > MAX_FRAMES) return true
        val limit = if (drainBytesPerSec > 0) maxOf((drainBytesPerSec * MAX_BACKLOG_MS / 1000).toLong(), MIN_BYTES)
            else UNMEASURED_MAX_BYTES
        return queueBytes > limit
    }
}

/** Rate limit of key frame requests after an overflow: at most one per [minIntervalMs]. */
class IdrThrottle(private val minIntervalMs: Long = MIN_INTERVAL_MS) {
    private var lastMs = NEVER

    /** True = request now (the time is remembered); false = a request is already pending. */
    @Synchronized
    fun tryRequest(nowMs: Long): Boolean {
        if (lastMs != NEVER && nowMs - lastMs < minIntervalMs) return false
        lastMs = nowMs
        return true
    }

    @Synchronized
    fun reset() {
        lastMs = NEVER
    }

    companion object {
        const val MIN_INTERVAL_MS = 1500L
        private const val NEVER = Long.MIN_VALUE
    }
}

/**
 * Bitrate driven by key frame sizes, for head units that drop the link on large key frames while the encoder's bitrate
 * does not bound the key frame size (Mobis CCNC: a moving map grew IDRs from 200 to 712 KB at 3.84 Mbit/s).
 * Every key frame above [limitBytes] lowers the bitrate by [downFactor] (not below [minBps]); [calmCount] key frames
 * in a row below [calmBytes] raise it by [upFactor] (not above [maxBps]).
 */
class IdrBitrateCeiling(
    private val maxBps: Int,
    private val minBps: Int = MIN_BPS,
    private val limitBytes: Int = LIMIT_BYTES,
    private val calmBytes: Int = CALM_BYTES,
    private val calmCount: Int = CALM_COUNT,
    private val downFactor: Double = DOWN_FACTOR,
    private val upFactor: Double = UP_FACTOR,
) {
    @Volatile var current = maxBps
        private set

    private var calm = 0

    /** Key frames above the limit while the bitrate is already at the floor, in a row. */
    var stuckAtFloor = 0
        private set

    /** A key frame of [size] bytes. Returns the new bitrate when it changed, otherwise null. */
    @Synchronized
    fun onKeyFrame(size: Int): Int? {
        if (size > limitBytes) {
            calm = 0
            val target = max(minBps, (current * downFactor).roundToInt())
            if (target >= current) {
                stuckAtFloor++
                return null
            }
            stuckAtFloor = 0
            current = target
            return target
        }
        stuckAtFloor = 0
        if (size >= calmBytes) {
            calm = 0
            return null
        }
        if (++calm < calmCount) return null
        calm = 0
        if (current >= maxBps) return null
        val target = min(maxBps, max(current + 1, (current * upFactor).roundToInt()))
        current = target
        return target
    }

    companion object {
        const val LIMIT_BYTES = 300 * 1024
        const val CALM_BYTES = 150 * 1024
        const val CALM_COUNT = 5
        const val MIN_BPS = 1_000_000
        const val DOWN_FACTOR = 0.7
        const val UP_FACTOR = 1.15
    }
}

/**
 * One-way bitrate ceiling cut by large key frames (VW ID, Honda XR-V): a key frame above [limitBytes] lowers the
 * ceiling to 0.75 of min(ceiling, current bitrate), not below [minBps], at most once per [intervalMs]. It never rises
 * again within the session.
 */
class IdrCeilingCut(
    startBps: Int,
    private val limitBytes: Int,
    private val minBps: Int,
    private val intervalMs: Long = 1000L,
) {
    @Volatile var ceiling = startBps
        private set
    private var lastCutMs = Long.MIN_VALUE

    /** A key frame of [size] bytes at [nowMs] while the encoder runs at [currentBps]; the new ceiling, or null. */
    @Synchronized
    fun onKeyFrame(size: Int, nowMs: Long, currentBps: Int = ceiling): Int? {
        if (size <= limitBytes) return null
        if (lastCutMs != Long.MIN_VALUE && nowMs - lastCutMs < intervalMs) return null
        val target = max(minBps, (min(ceiling, currentBps) * 0.75).toInt())
        if (target >= ceiling) return null
        ceiling = target
        lastCutMs = nowMs
        return target
    }
}

/**
 * Honda XR-V (20772122) resets USB after a key frame of ~605 KiB or more, whatever the bitrate. A key frame above
 * [limit] is not sent: a new one is requested and P frames are dropped until a key frame that fits arrives.
 */
class IdrSizeGuard(private val limit: Int) {
    enum class Verdict { SEND, DROP_REQUEST_IDR, DROP }

    private var waiting = false

    @Synchronized
    fun decide(size: Int, keyFrame: Boolean): Verdict {
        if (keyFrame) {
            if (size > limit) {
                waiting = true
                return Verdict.DROP_REQUEST_IDR
            }
            waiting = false
            return Verdict.SEND
        }
        return if (waiting) Verdict.DROP else Verdict.SEND
    }

    @Synchronized
    fun reset() {
        waiting = false
    }
}

/**
 * When the head unit stops reading, one video write blocks (a 168 KB frame waited 56 s in one field log). Control
 * messages share the link, so nothing can be sent around that write; what can be saved is the encoder's work. After
 * [suspendAfterMs] of one blocked video write the encoder should be suspended; when writes move again it resumes with
 * a key frame, so the head unit gets a current picture instead of a backlog.
 */
class WriteStallGuard(private val suspendAfterMs: Long = SUSPEND_AFTER_MS) {
    enum class Action { SUSPEND, RESUME }

    var suspended = false
        private set

    /** Stalls that reached [suspendAfterMs]. */
    var stalls = 0
        private set

    @Synchronized
    fun update(videoWriteAgeMs: Long): Action? = when {
        !suspended && videoWriteAgeMs >= suspendAfterMs -> {
            suspended = true
            stalls++
            Action.SUSPEND
        }
        suspended && videoWriteAgeMs < suspendAfterMs -> {
            suspended = false
            Action.RESUME
        }
        else -> null
    }

    companion object {
        const val SUSPEND_AFTER_MS = 5_000L
        const val POLL_MS = 250L
    }
}

/**
 * Bandwidth-adaptive bitrate. When the video queue overflows, the target drops to [HEADROOM] of the measured drain rate
 * (at most halving per step, not below [minBps], at most once per [downIntervalMs], not while one write is stalled
 * for [STALL_MS]); after [upAfterMs] without congestion it rises by
 * [UP_FACTOR] per step until it reaches the negotiated bitrate again, where it ends (null = no link limit). The
 * encoder then runs at a rate the link can carry instead of losing frames to the queue limit.
 */
class LinkBitrate(
    private val minBps: Int = MIN_BPS,
    private val downIntervalMs: Long = DOWN_INTERVAL_MS,
    private val upAfterMs: Long = UP_AFTER_MS,
) {
    /** Current link limit in bit/s, or null while the link carries the negotiated bitrate. */
    var target: Int? = null
        private set

    private var lastDownMs = Long.MIN_VALUE
    private var lastCongestionMs = Long.MIN_VALUE
    private var lastUpMs = Long.MIN_VALUE

    /** Link capacity in bit/s measured at the last cut, or 0 when the drain was not measured. */
    private var capacityBps = 0L

    /** The target set by the last cut: the rate known to have relieved the link. */
    private var holdBps = 0

    /** Consecutive checks that found a frame queued for [SETTLE_BACKLOG_MS] or longer. */
    private var backloggedTicks = 0

    /** The queue overflowed at [nowMs]. Returns the new target when it dropped, otherwise null. */
    @Synchronized
    fun onCongestion(nowMs: Long, drainBytesPerSec: Double, negotiatedBps: Int, writeAgeMs: Long = 0): Int? {
        lastCongestionMs = nowMs
        val current = target ?: negotiatedBps
        // A head unit that stopped reading is a stall (WriteStallGuard), not a slow link: the rate says nothing then.
        if (writeAgeMs >= STALL_MS) return null
        if (lastDownMs != Long.MIN_VALUE && nowMs - lastDownMs < downIntervalMs) return null
        // A drain far below the floor is a meter window that caught a pause, not a link rate.
        val measured = drainBytesPerSec * 8 >= minBps / 2
        val fromDrain = if (measured) (drainBytesPerSec * 8 * HEADROOM).toLong() else (current * 0.7).toLong()
        // At most halve per step, so one short hiccup cannot throw the picture to the floor.
        val next = fromDrain.coerceIn(maxOf(minBps, current / 2).toLong(), current.toLong()).toInt()
        if (next >= current * 0.95) return null
        target = next
        lastDownMs = nowMs
        capacityBps = if (measured) (drainBytesPerSec * 8).toLong() else 0L
        holdBps = next
        return next
    }

    /**
     * Periodic check at [nowMs]. Returns the new target when it rose; [negotiatedBps] when the limit ended. The step
     * waits [upAfterMs] after the last congestion and after the previous step, and only while the link was busy less
     * than [RAISE_BELOW_BUSY] of the last measurement window ([linkBusy]). Above the last cut and above [HEADROOM] of
     * the capacity measured at that cut it also waits [PROBE_HOLD_MS] after the last congestion. A queue that stays backed up
     * ([backlogMs], the age of the oldest queued video frame) lowers the target further instead (see [settle]).
     */
    @Synchronized
    fun onTick(
        nowMs: Long,
        negotiatedBps: Int,
        linkBusy: Double = 0.0,
        drainBytesPerSec: Double = 0.0,
        backlogMs: Long = 0L,
    ): Int? {
        val t = target ?: return null
        settle(nowMs, t, drainBytesPerSec, backlogMs)?.let { return it }
        if (backloggedTicks > 0) return null
        // A link that is busy most of the time is carrying about what it can: probing higher would only congest it.
        if (linkBusy >= RAISE_BELOW_BUSY) return null
        if (nowMs - lastCongestionMs < upAfterMs || (lastUpMs != Long.MIN_VALUE && nowMs - lastUpMs < upAfterMs)) {
            return null
        }
        if (nowMs - lastDownMs < upAfterMs) return null
        var next = (t * UP_FACTOR).toInt()
        // Up to the capacity measured at the last cut steps are quick; above it, only after a longer calm period,
        // so a link that really is that slow is not pushed into congestion again every few seconds.
        val known = maxOf((capacityBps * HEADROOM).toInt(), holdBps)
        if (next > known && nowMs - lastCongestionMs < PROBE_HOLD_MS) {
            if (t >= known) return null
            next = known
        }
        lastUpMs = nowMs
        if (next >= negotiatedBps) {
            target = null
            return negotiatedBps
        }
        target = next
        return next
    }

    /**
     * A cut that was limited to a halving can leave the stream right at the link rate: no frame is refused, but the
     * queue never empties and the picture lags. When the queue has held a frame for [SETTLE_BACKLOG_MS] or longer on
     * [SETTLE_TICKS] checks in a row, the target moves on to [HEADROOM] of the measured drain.
     */
    private fun settle(nowMs: Long, t: Int, drainBytesPerSec: Double, backlogMs: Long): Int? {
        backloggedTicks = if (backlogMs >= SETTLE_BACKLOG_MS) backloggedTicks + 1 else 0
        if (backloggedTicks < SETTLE_TICKS || drainBytesPerSec * 8 < minBps / 2 || nowMs - lastDownMs < downIntervalMs) {
            return null
        }
        val fit = (drainBytesPerSec * 8 * HEADROOM).toLong()
        if (t <= fit * 1.05) return null
        val next = fit.coerceIn(maxOf(minBps, t / 2).toLong(), t.toLong()).toInt()
        if (next >= t) return null
        target = next
        lastDownMs = nowMs
        lastCongestionMs = nowMs
        capacityBps = (drainBytesPerSec * 8).toLong()
        holdBps = next
        backloggedTicks = 0
        return next
    }

    @Synchronized
    fun reset() {
        target = null
        backloggedTicks = 0
        capacityBps = 0L
        holdBps = 0
        lastDownMs = Long.MIN_VALUE
        lastCongestionMs = Long.MIN_VALUE
        lastUpMs = Long.MIN_VALUE
    }

    companion object {
        const val MIN_BPS = 500_000
        const val HEADROOM = 0.8
        const val UP_FACTOR = 1.25
        const val DOWN_INTERVAL_MS = 1_000L
        const val UP_AFTER_MS = 3_000L
        const val STALL_MS = 1_000L
        const val RAISE_BELOW_BUSY = 0.6
        const val PROBE_HOLD_MS = 10_000L
        const val SETTLE_BACKLOG_MS = 150L
        const val SETTLE_TICKS = 3
    }
}
