package carlife.phone.video

import carlife.phone.transport.DrainMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPacingTest {

    // ---------------- queue limit, key frame requests, drain ----------------

    @Test
    fun idrThrottleLimitsRequestsToOncePerInterval() {
        val t = IdrThrottle()
        assertTrue(t.tryRequest(0))
        assertFalse(t.tryRequest(10))
        assertFalse(t.tryRequest(1499))
        assertTrue(t.tryRequest(1500))
        assertFalse(t.tryRequest(2999)) // a refusal does not move the time
        assertTrue(t.tryRequest(3000))
        t.reset()
        assertTrue(t.tryRequest(3001))
    }

    @Test
    fun idrRequestsOverTenSecondsOfConstantOverflow() {
        val t = IdrThrottle()
        var n = 0
        for (ms in 0 until 10_000 step 33) if (t.tryRequest(ms.toLong())) n++
        assertTrue("requests $n", n in 6..7)
    }

    @Test
    fun drainMeterMeasuresVideoBytesOverBusyTime() {
        val m = DrainMeter()
        assertEquals(0.0, m.bytesPerSec, 0.0)
        var now = 0L
        repeat(40) {
            now += 33
            m.onWrite(now, true, 7 * 1024, 32_500_000L)
        }
        assertEquals(215_000.0, m.bytesPerSec, 8_000.0)
    }

    @Test
    fun drainMeterCountsAudioTimeButNotAudioBytes() {
        val m = DrainMeter()
        var now = 0L
        repeat(60) {
            now += 20
            m.onWrite(now, true, 2000, 10_000_000L)
            now += 20
            m.onWrite(now, false, 2000, 10_000_000L)
        }
        assertEquals(100_000.0, m.bytesPerSec, 5_000.0)
    }

    @Test
    fun drainMeterIgnoresWindowsWithoutVideoOrBusyTime() {
        val m = DrainMeter()
        var now = 0L
        repeat(30) {
            now += 100
            m.onWrite(now, false, 100, 1_000_000L)
        }
        assertEquals(0.0, m.bytesPerSec, 0.0)
        repeat(5) {
            now += 400
            m.onWrite(now, true, 100, 1_000_000L)
        }
        assertEquals(0.0, m.bytesPerSec, 0.0)
    }

    @Test
    fun overflowByFramesBytesAndUnmeasuredDrain() {
        val drain = 210.0 * 1024 // ~105 KB = 500 ms
        assertFalse(VideoQueueLimit.overflow(0, 0, drain))
        assertFalse(VideoQueueLimit.overflow(30, 100_000, drain))
        assertTrue(VideoQueueLimit.overflow(31, 1_000, drain))
        assertTrue(VideoQueueLimit.overflow(5, 110_000, drain))
        // until the drain is measured: 512 KB
        assertFalse(VideoQueueLimit.overflow(5, 500_000, 0.0))
        assertTrue(VideoQueueLimit.overflow(5, 540_000, 0.0))
        // very slow drain: at least 64 KB
        assertFalse(VideoQueueLimit.overflow(5, 60_000, 10_000.0))
        assertFalse(VideoQueueLimit.overflow(0, 0, 10_000.0))
        assertEquals(500L, VideoQueueLimit.backlogMs(105_000, 210_000.0))
        assertEquals(0L, VideoQueueLimit.backlogMs(105_000, 0.0))
    }

    @Test
    fun drainMeterTakesASlowdownAtOnceButSmoothsARise() {
        val m = DrainMeter()
        var now = 0L
        repeat(32) { now += 33; m.onWrite(now, true, 33_000, 33_000_000L) } // 1 MB/s, one full window
        assertEquals(1_000_000.0, m.bytesPerSec, 50_000.0)
        assertEquals(1.0, m.busyFraction, 0.05)
        repeat(31) { now += 33; m.onWrite(now, true, 3_300, 33_000_000L) } // 100 KB/s: no averaging with 1 MB/s
        assertEquals(100_000.0, m.bytesPerSec, 10_000.0)
        repeat(31) { now += 33; m.onWrite(now, true, 33_000, 33_000_000L) } // back to 1 MB/s: halfway
        assertEquals(550_000.0, m.bytesPerSec, 50_000.0)
        repeat(31) { now += 33; m.onWrite(now, true, 3_300, 3_300_000L) } // writes take a tenth of the time
        assertEquals(0.1, m.busyFraction, 0.02)
    }

    @Test
    fun overflowWhenTheOldestQueuedFrameWaitedTooLong() {
        val fast = 10_000_000.0
        assertFalse(VideoQueueLimit.overflow(1, 30_000, fast, 0))
        assertFalse(VideoQueueLimit.overflow(1, 30_000, fast, VideoQueueLimit.MAX_BACKLOG_MS))
        assertTrue(VideoQueueLimit.overflow(1, 30_000, fast, VideoQueueLimit.MAX_BACKLOG_MS + 1))
        // the byte and frame limits still apply
        assertTrue(VideoQueueLimit.overflow(31, 1_000, fast, 0))
        assertTrue(VideoQueueLimit.overflow(5, 540_000, 0.0, 0))
    }

    @Test
    fun linkBitrateFollowsTheDrainDownAndStepsBackUp() {
        val b = LinkBitrate()
        val full = 2_560_000
        // 160 KB/s drain: 0.8 x 1.28 Mbit/s
        assertEquals(1_280_000, b.onCongestion(0, 160_000.0, full))
        assertNull(b.onCongestion(500, 50_000.0, full)) // once per second
        assertEquals(640_000, b.onCongestion(1_000, 50_000.0, full)) // at most halving per step
        assertEquals(640_000, b.target)
        assertNull(b.onTick(3_999, full)) // 3 s after the last congestion
        assertNull(b.onTick(4_000, full, linkBusy = 0.9)) // a saturated link is not probed
        // capacity measured at the last cut: 400 kbit/s; quick steps stop at 0.8 of it, then wait 10 s
        assertNull(b.onTick(4_000, full, linkBusy = 0.3))
        assertNull(b.onTick(10_999, full))
        assertEquals(800_000, b.onTick(11_000, full))
        assertNull(b.onTick(13_999, full))
        assertEquals(1_000_000, b.onTick(14_000, full))
        var now = 14_000L
        var last = 0
        while (b.target != null) { now += 3_000; last = b.onTick(now, full) ?: last }
        assertEquals(full, last) // ends exactly at the negotiated bitrate
        assertNull(b.onTick(now + 3_000, full))
    }

    @Test
    fun linkBitrateStepsQuicklyUpToTheMeasuredCapacity() {
        val b = LinkBitrate()
        val full = 2_560_000
        // 150 KB/s = 1.2 Mbit/s capacity: cut to the halving floor 1.28 Mbit/s; known capacity 0.96 Mbit/s
        assertEquals(1_280_000, b.onCongestion(0, 150_000.0, full))
        assertNull(b.onTick(3_000, full)) // already above the known capacity: hold
        assertEquals(1_600_000, b.onTick(10_000, full))
        // a faster link (500 KB/s) measured at the next cut: quick steps up to 0.8 x 4 Mbit/s
        val c = LinkBitrate()
        assertEquals(2_400_000, c.onCongestion(0, 375_000.0, 3_840_000)) // 0.8 x 3 Mbit/s
        assertNull(c.onTick(3_000, 3_840_000)) // 3.0 Mbit/s would exceed 0.8 x 3 Mbit/s
        assertEquals(3_000_000, c.onTick(10_000, 3_840_000))
        assertEquals(3_750_000, c.onTick(13_000, 3_840_000))
        assertEquals(3_840_000, c.onTick(16_000, 3_840_000))
        assertNull(c.target)
    }

    @Test
    fun linkBitrateIgnoresStallsSmallDipsAndKeepsAFloor() {
        val b = LinkBitrate()
        assertNull(b.onCongestion(0, 10_000.0, 2_560_000, writeAgeMs = LinkBitrate.STALL_MS))
        assertNull(b.target)
        assertNull(b.onCongestion(0, 2_560_000 / 8 / 0.8 * 0.97, 2_560_000)) // less than 5 % lower: no change
        var now = 0L
        repeat(10) { now += 1_000; b.onCongestion(now, 1_000.0, 2_560_000) }
        assertEquals(LinkBitrate.MIN_BPS, b.target)
        // unmeasured drain: 0.7 of the current rate
        val c = LinkBitrate()
        assertEquals(1_792_000, c.onCongestion(0, 0.0, 2_560_000))
        c.reset()
        assertNull(c.target)
    }

    @Test
    fun linkBitrateHoldsAtTheLastCutWhenTheDrainWasNotMeasured() {
        val b = LinkBitrate()
        val full = 2_560_000
        // a meter window that caught a pause (13 B/s) is no link rate: 0.7 of the current rate instead
        assertEquals(1_792_000, b.onCongestion(0, 13.0, full))
        assertEquals(1_254_400, b.onCongestion(1_000, 0.0, full))
        // the second cut relieved the link: no probe above it within 10 s of the last congestion
        assertNull(b.onTick(4_000, full))
        assertNull(b.onTick(10_999, full))
        assertEquals(1_568_000, b.onTick(11_000, full))
    }

    @Test
    fun linkBitrateSettlesUnderTheDrainWhileTheQueueStaysBackedUp() {
        val b = LinkBitrate()
        val full = 2_560_000
        assertEquals(1_280_000, b.onCongestion(0, 160_000.0, full)) // limited to halving
        // the queue keeps a frame waiting at the 0.15 Mbit/s drain: three checks in a row, at least 1 s after the cut
        assertNull(b.onTick(750, full, drainBytesPerSec = 150_000.0, backlogMs = 200))
        assertNull(b.onTick(1_000, full, drainBytesPerSec = 150_000.0, backlogMs = 200))
        assertEquals(960_000, b.onTick(1_250, full, drainBytesPerSec = 150_000.0, backlogMs = 200))
        // a short backlog (one key frame) resets the count, and a backed-up queue never raises the rate
        assertNull(b.onTick(5_000, full, drainBytesPerSec = 150_000.0, backlogMs = 200))
        assertNull(b.onTick(5_250, full, drainBytesPerSec = 150_000.0, backlogMs = 0))
        assertNull(b.onTick(5_500, full, drainBytesPerSec = 150_000.0, backlogMs = 200))
        assertNull(b.onTick(5_750, full, drainBytesPerSec = 150_000.0, backlogMs = 200))
        assertEquals(960_000, b.target)
        // already under 0.8 of the drain: a backlog does not cut further
        repeat(4) { assertNull(b.onTick(6_000L + it * 250, full, drainBytesPerSec = 200_000.0, backlogMs = 200)) }
        assertEquals(960_000, b.target)
    }

    // ---------------- Mobis CCNC: bitrate by key frame size ----------------

    private val max = 3_840_000
    private val big = 310 * 1024
    private val small = 100 * 1024

    @Test
    fun ceilingStartsAtMaxAndSmallKeyFramesDoNothing() {
        val c = IdrBitrateCeiling(max)
        assertEquals(max, c.current)
        repeat(20) { assertNull(c.onKeyFrame(small)) }
        assertEquals(max, c.current)
    }

    @Test
    fun keyFrameAboveLimitCutsBy30PercentEachTime() {
        val c = IdrBitrateCeiling(max)
        assertEquals(2_688_000, c.onKeyFrame(big))
        assertEquals(1_881_600, c.onKeyFrame(big))
        assertEquals(1_317_120, c.onKeyFrame(big))
        assertEquals(1_000_000, c.onKeyFrame(big)) // floor
        assertNull(c.onKeyFrame(big))
        assertEquals(1_000_000, c.current)
    }

    @Test
    fun ceilingLimitIsInclusive() {
        val c = IdrBitrateCeiling(max)
        assertNull(c.onKeyFrame(IdrBitrateCeiling.LIMIT_BYTES))
        assertEquals(2_688_000, c.onKeyFrame(IdrBitrateCeiling.LIMIT_BYTES + 1))
    }

    @Test
    fun fiveCalmKeyFramesInARowRaiseBy15PercentUpToMax() {
        val c = IdrBitrateCeiling(max)
        c.onKeyFrame(big)
        c.onKeyFrame(big) // 1 881 600
        repeat(4) { assertNull(c.onKeyFrame(small)) }
        assertEquals(2_163_840, c.onKeyFrame(small))
        repeat(4) { assertNull(c.onKeyFrame(small)) }
        assertEquals(2_488_416, c.onKeyFrame(small))
        var last = c.current
        repeat(60) { c.onKeyFrame(small)?.let { v -> last = v } }
        assertEquals(max, last)
        assertEquals(max, c.current)
    }

    @Test
    fun midSizeKeyFrameBreaksTheCalmStreak() {
        val c = IdrBitrateCeiling(max)
        c.onKeyFrame(big)
        repeat(4) { c.onKeyFrame(small) }
        assertNull(c.onKeyFrame(200 * 1024))
        repeat(4) { assertNull(c.onKeyFrame(small)) }
        assertEquals(2_688_000 * 115 / 100, c.onKeyFrame(small))
    }

    @Test
    fun stuckAtFloorCountsAndResets() {
        val f = IdrBitrateCeiling(1_200_000)
        assertEquals(1_000_000, f.onKeyFrame(big))
        assertEquals(0, f.stuckAtFloor)
        assertNull(f.onKeyFrame(big))
        assertEquals(1, f.stuckAtFloor)
        assertNull(f.onKeyFrame(big))
        assertEquals(2, f.stuckAtFloor)
        f.onKeyFrame(small)
        assertEquals(0, f.stuckAtFloor)
    }

    // ---------------- VW ID / Honda XR-V ----------------

    @Test
    fun ceilingCutIsOneWayAndRateLimited() {
        val cut = IdrCeilingCut(6_000_000, 450_000, 1_500_000)
        assertNull(cut.onKeyFrame(450_000, 0))
        assertEquals(4_500_000, cut.onKeyFrame(450_001, 0))
        assertNull(cut.onKeyFrame(600_000, 999)) // at most once a second
        assertEquals(3_375_000, cut.onKeyFrame(600_000, 1_000))
        // the encoder already runs lower than the ceiling: cut from the current bitrate
        assertEquals(1_500_000, cut.onKeyFrame(600_000, 2_000, currentBps = 1_000_000))
        assertNull(cut.onKeyFrame(600_000, 3_000))
        assertEquals(1_500_000, cut.ceiling)
    }

    @Test
    fun sizeGuardDropsOversizedKeyFramesAndTheirPFrames() {
        val g = IdrSizeGuard(580_000)
        assertEquals(IdrSizeGuard.Verdict.SEND, g.decide(580_000, keyFrame = true))
        assertEquals(IdrSizeGuard.Verdict.SEND, g.decide(20_000, keyFrame = false))
        assertEquals(IdrSizeGuard.Verdict.DROP_REQUEST_IDR, g.decide(580_001, keyFrame = true))
        assertEquals(IdrSizeGuard.Verdict.DROP, g.decide(20_000, keyFrame = false))
        assertEquals(IdrSizeGuard.Verdict.SEND, g.decide(400_000, keyFrame = true))
        assertEquals(IdrSizeGuard.Verdict.SEND, g.decide(20_000, keyFrame = false))
        g.decide(700_000, keyFrame = true)
        g.reset()
        assertEquals(IdrSizeGuard.Verdict.SEND, g.decide(20_000, keyFrame = false))
    }

    // ---------------- blocked writes ----------------

    @Test
    fun stallGuardSuspendsOnceAndResumesWhenWritesMove() {
        val g = WriteStallGuard(5_000)
        assertNull(g.update(0))
        assertNull(g.update(4_999))
        assertEquals(WriteStallGuard.Action.SUSPEND, g.update(5_000))
        assertTrue(g.suspended)
        // the same write kept growing: no repeated suspend
        assertNull(g.update(31_584))
        assertNull(g.update(56_641))
        assertEquals(WriteStallGuard.Action.RESUME, g.update(0))
        assertFalse(g.suspended)
        assertNull(g.update(300))
        assertEquals(1, g.stalls)
    }

    @Test
    fun eachStallIsCounted() {
        val g = WriteStallGuard(5_000)
        repeat(3) {
            assertEquals(WriteStallGuard.Action.SUSPEND, g.update(6_000))
            assertEquals(WriteStallGuard.Action.RESUME, g.update(10))
        }
        assertEquals(3, g.stalls)
    }
}
