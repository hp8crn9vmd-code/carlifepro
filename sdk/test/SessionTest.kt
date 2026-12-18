package carlife.phone.sdk

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    private val empty = object : Listener {}

    @Test fun fitRejectsBarsAndPreservesPointerIds() {
        val tap = Touch(5, 1920, 1080, listOf(Point(8, 960, 540), Point(3, 960, 0)))
        val adjusted = tap.fit(1080, 1920)!!
        assertEquals(listOf(Point(8, 540, 960), Point(3, 540, 0)), adjusted.points)
        assertNull(tap.fit(0, 0))
        assertNull(tap.copy(points = tap.points + Point(7, 10, 400)).fit(1080, 1920))
        assertEquals(tap, tap.fit(1920, 1080))
        // exactly on a pixel boundary: 768x432 letterboxes 1600x720 at 0.48 with 43.2 px bars; y 372 -> 685 (QA-20)
        assertEquals(listOf(Point(0, 447, 685)), Touch(0, 768, 432, listOf(Point(0, 215, 372))).fit(1600, 720)!!.points)
    }

    @Test fun terminalOutcomesNeverRetry() {
        for (reason in Reason.entries - setOf(Reason.LOST, Reason.TIMEOUT)) {
            val result = ProjectionSession(Endpoint(Mode.USB_ONLY) { reason }, empty, 8).start()
            assertTrue(result.awaitClosed(1000))
            assertEquals(reason, result.state.reason)
            assertEquals(1, result.state.attempt)
        }
    }

    @Test fun reconnectInvalidatesHandlesAndBoundsDiagnostics() {
        var calls = 0
        var released = 0
        var first: Output? = null
        val endpoint = Endpoint(Mode.WIRELESS) { run ->
            run.own { released++ }
            if (++calls == 1) {
                val format = Format(1280, 720, 30, 2000000, Avc.BASELINE, Audio.PCM16_LE, 48000)
                val stream = Output(format, run, {}, { _, _, _ -> true }, { _, _ -> true })
                run.publish(stream)
                first = stream
                check(stream.video(byteArrayOf(1), 0, true))
                check(stream.audio(ByteArray(4), 0))
                run.pause()
                check(!stream.audio(ByteArray(4), 0))
                Reason.TIMEOUT
            } else {
                check(released == 1 && first?.active == false)
                repeat(100) { run.phase(Phase.NEGOTIATING) }
                Reason.DISCONNECTED
            }
        }
        val session = ProjectionSession(endpoint, object : Listener {
            override fun onEvent(event: Event) { error("sensitive text") }
        }).start()
        assertTrue(session.awaitClosed(3000))
        assertFalse(first!!.video(byteArrayOf(1), 1, false))
        val d = session.diagnostics()
        assertEquals(64, d.events.size)
        assertEquals(2, released)
        assertEquals(2, session.state.attempt)
        assertEquals(Reason.DISCONNECTED, session.state.reason)
        assertTrue(d.callbackErrors > 100)
        assertEquals(1L, d.videoFrames)
        assertEquals(1L, d.audioPackets)
        assertEquals(2L, d.dropped)
        assertFalse(d.toString().contains("sensitive text"))
    }

    @Test fun aLinkThatPlayedEarnsAFreshRetryBudget() {
        // QA-30: with a total budget, the third drop of a long drive ended a session that had recovered twice.
        val format = Format(1280, 720, 30, 2000000, Avc.BASELINE, Audio.PCM16_LE, 48000)
        var calls = 0
        val session = ProjectionSession(Endpoint(Mode.WIRELESS) { run ->
            if (++calls > 5) return@Endpoint Reason.DISCONNECTED
            run.publish(Output(format, run, {}, { _, _, _ -> true }, { _, _ -> true }))
            Reason.LOST
        }, empty, 1).start()
        assertTrue(session.awaitClosed(3000))
        assertEquals(6, session.state.attempt)
        assertEquals(Reason.DISCONNECTED, session.state.reason)
        val retries = session.diagnostics().events.filter { it.phase == Phase.RETRYING }
        assertEquals(5, retries.size)
        // every retry after a played link starts again at the first backoff step (250 ms)
        assertTrue(session.state.elapsedMs < 5 * 250 + 600)
    }

    @Test fun failuresInARowStillEndTheSession() {
        val format = Format(1280, 720, 30, 2000000, Avc.BASELINE, Audio.PCM16_LE, 48000)
        var calls = 0
        val session = ProjectionSession(Endpoint(Mode.WIRELESS) { run ->
            if (++calls == 1) run.publish(Output(format, run, {}, { _, _, _ -> true }, { _, _ -> true }))
            Reason.LOST
        }, empty, 1).start()
        assertTrue(session.awaitClosed(3000))
        // played then lost: one outage starts with a budget of 1; the retry is lost without playing: the end
        assertEquals(2, session.state.attempt)
        assertEquals(Reason.LOST, session.state.reason)
        val unplayed = ProjectionSession(Endpoint(Mode.WIRELESS) { Reason.TIMEOUT }, empty, 0).start()
        assertTrue(unplayed.awaitClosed(1000))
        assertEquals(1, unplayed.state.attempt)
        assertEquals(Reason.TIMEOUT, unplayed.state.reason)
    }

    @Test fun cancellationInterruptsBackoff() {
        val retry = CountDownLatch(1)
        val session = ProjectionSession(Endpoint(Mode.USB_ONLY) { Reason.LOST }, object : Listener {
            override fun onEvent(event: Event) { if (event.phase == Phase.RETRYING) retry.countDown() }
        }, 8).start()
        assertTrue(retry.await(1, TimeUnit.SECONDS))
        session.close()
        assertTrue(session.awaitClosed(1000))
        assertEquals(1, session.state.attempt)
        assertEquals(Reason.CANCELLED, session.state.reason)
    }

    @Test fun concurrentStopReleasesExactlyOnce() {
        repeat(200) {
            val ready = CountDownLatch(1)
            val releases = AtomicInteger()
            val session = ProjectionSession(Endpoint(Mode.WIRELESS) { run ->
                val latch = CountDownLatch(1)
                run.own { releases.incrementAndGet(); latch.countDown() }
                ready.countDown()
                latch.await()
                Reason.LOST
            }, empty).start()
            assertTrue(ready.await(1, TimeUnit.SECONDS))
            val closer = Thread { session.close() }.apply { start() }
            session.close()
            closer.join()
            assertTrue(session.awaitClosed(1000))
            assertEquals(Reason.CANCELLED, session.state.reason)
            assertEquals(1, releases.get())
        }
    }

    @Test fun stopBeforeStartAndInvalidParameters() {
        val endpoint = Endpoint(Mode.USB_ONLY) { error("must never run") }
        val session = ProjectionSession(endpoint, empty)
        session.close()
        assertTrue(session.awaitClosed(0))
        assertThrows(IllegalStateException::class.java) { session.start() }
        assertThrows(IllegalArgumentException::class.java) { ProjectionSession(endpoint, empty, 9) }
        assertThrows(IllegalArgumentException::class.java) { routes().debug(Mode.USB_ONLY, 4444) }
        assertThrows(IllegalArgumentException::class.java) { routes().debug(Mode.WIRELESS_DEBUGGING, 0) }
    }
}
