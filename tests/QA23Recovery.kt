package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.*
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/*
 * QA-23 session recovery: 1,000 seeded reconnect cycles through the real SDK endpoint and ProjectionSession, on all
 * four routes. In each cycle the first attempt fails at one stage:
 *  - recoverable: the route cannot open (I/O error, timeout), the link drops before the greeting, the head unit never
 *    greets (setup deadline), the link drops after the greeting, or it drops while playing. The session must retry
 *    once with the matching reason, reach PLAYING on the second attempt, and send video there.
 *  - terminal: the head unit ends the session (MD_EXIT), rejects the phone (HU_AUTHEN_RESULT), the route is denied
 *    (SecurityException) or invalid (IllegalArgumentException). The session must end with that reason and never retry.
 * Every Output handed out by an attempt that ended must be inactive and refuse video, audio and configuration, and
 * nothing it is given may reach any transport. Every transport opened must be closed.
 */

private enum class Stage(val reason: Reason, val retried: Boolean) {
    OPEN_IO(Reason.LOST, true),
    OPEN_TIMEOUT(Reason.TIMEOUT, true),
    DROP_BEFORE_GREETING(Reason.LOST, true),
    NO_GREETING(Reason.TIMEOUT, true),
    DROP_AFTER_GREETING(Reason.LOST, true),
    DROP_WHILE_PLAYING(Reason.LOST, true),
    MD_EXIT(Reason.DISCONNECTED, false),
    REJECTED(Reason.REJECTED, false),
    DENIED(Reason.DENIED, false),
    INVALID(Reason.INVALID, false),
}

private val MODES = listOf(Mode.USB_ONLY to TransportKind.USB_AOA, Mode.USB_DEBUGGING to TransportKind.TCP_STREAM,
    Mode.WIRELESS_DEBUGGING to TransportKind.TCP_STREAM, Mode.WIRELESS to TransportKind.WIFI_TCP6)

private val IDR = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
    0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0, 0x11)

private fun until(timeoutMs: Long, what: String, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) { check(System.nanoTime() < end) { "timeout waiting for $what" }; Thread.sleep(2) }
}

private fun greet(t: FakeTransport) = t.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))

private fun play(t: FakeTransport) {
    greet(t)
    t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
    t.cmd(MsgType.VIDEO_ENCODER_START)
}

private fun videoSent(t: FakeTransport) = t.on(Channel.VIDEO).count { it.data?.let { d -> d.type == MsgType.VIDEO_DATA && d.data.isNotEmpty() } == true }

/** One cycle; returns null on success or a failure description. */
private fun cycle(index: Int, stage: Stage, mode: Mode, kind: TransportKind): String? {
    val opens = AtomicInteger()
    val fixtures = CopyOnWriteArrayList<FakeTransport>()
    val events = CopyOnWriteArrayList<Event>()
    val outputs = CopyOnWriteArrayList<Pair<Int, Output>>()
    val endpoint = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), 200).endpoint(mode) {
        val attempt = opens.incrementAndGet()
        if (attempt == 1) when (stage) {
            Stage.OPEN_IO -> throw IOException("route failed")
            Stage.OPEN_TIMEOUT -> throw SocketTimeoutException("route timed out")
            Stage.DENIED -> throw SecurityException("no permission")
            Stage.INVALID -> throw IllegalArgumentException("bad route")
            else -> Unit
        }
        val fake = FakeTransport(kind)
        fixtures += fake
        object : Transport by fake {
            override fun start(sink: (Int, ByteArray) -> Unit, onWritten: (Int, ByteArray) -> Unit, onClosed: (String) -> Unit) {
                fake.start(sink, onWritten, onClosed)
                if (attempt > 1) { play(fake); return }
                when (stage) {
                    Stage.DROP_BEFORE_GREETING -> fake.fail("cable pulled")
                    Stage.NO_GREETING -> Unit
                    Stage.DROP_AFTER_GREETING -> { greet(fake); fake.fail("link lost") }
                    Stage.REJECTED -> { greet(fake); fake.cmd(MsgType.HU_AUTHEN_RESULT, byteArrayOf(8, 0)) }
                    Stage.DROP_WHILE_PLAYING, Stage.MD_EXIT -> play(fake) // failed by the test once the output is out
                    else -> play(fake)
                }
            }
        }
    }
    val session = ProjectionSession(endpoint, object : Listener {
        override fun onEvent(event: Event) { events += event }
        override fun onStream(output: Output) { outputs += events.lastOrNull { it.phase == Phase.PLAYING }!!.attempt to output }
    }, retries = 2).start()
    try {
        if (stage == Stage.DROP_WHILE_PLAYING || stage == Stage.MD_EXIT) {
            until(3_000, "first output") { outputs.isNotEmpty() }
            val first = outputs.first().second
            if (!first.video(IDR, 0, true)) return "first output refused a key frame while playing"
            if (stage == Stage.MD_EXIT) fixtures[0].cmd(MsgType.MD_EXIT) else fixtures[0].fail("link lost while playing")
        }
        if (!stage.retried) {
            if (!session.awaitClosed(3_000)) return "terminal stage did not end the session"
            val s = session.state
            if (s.reason != stage.reason || s.attempt != 1 || opens.get() != 1) return "ended ${s.reason} at attempt ${s.attempt} after ${opens.get()} opens"
            if (events.any { it.phase == Phase.RETRYING }) return "retried after a terminal stage"
        } else {
            until(4_000, "second attempt playing") { outputs.any { it.first == 2 } }
            val retry = events.filter { it.phase == Phase.RETRYING }
            if (retry.size != 1 || retry[0].reason != stage.reason || retry[0].attempt != 1) return "retry events $retry"
            val current = outputs.last { it.first == 2 }.second
            if (!current.active || !current.video(IDR, 0, true)) return "recovered output does not send"
            if (videoSent(fixtures.last()) != 1) return "recovered video did not reach the new transport"
        }
        // Stale handles: every output of an attempt that ended.
        val live = if (stage.retried) outputs.last { it.first == 2 }.second else null
        val before = fixtures.map { videoSent(it) }
        for ((_, o) in outputs) if (o !== live) {
            if (o.active || o.video(IDR, 33_000, true) || o.configure(IDR) || o.audio(ByteArray(1920), 33_000)) return "stale output accepted data"
        }
        if (fixtures.map { videoSent(it) } != before) return "a stale output reached a transport"
        session.close()
        if (!session.awaitClosed(3_000)) return "close did not finish"
        if (outputs.any { it.second.active || it.second.video(IDR, 66_000, true) }) return "output active after close"
        if (fixtures.any { !it.closed }) return "transport left open"
        val expectedOpens = if (stage.retried) 2 else 1
        if (opens.get() != expectedOpens) return "${opens.get()} opens"
        if (events.last().phase != Phase.CLOSED) return "last event ${events.last()}"
        if (stage.retried && events.last().reason != Reason.CANCELLED) return "closed with ${events.last().reason}"
        return null
    } finally {
        session.close()
    }
}

fun main() {
    val random = Random(23)
    val plan = List(1_000) { i -> Triple(i, Stage.entries[random.nextInt(Stage.entries.size)], MODES[random.nextInt(MODES.size)]) }
    val failures = ConcurrentHashMap<Int, String>()
    val byStage = ConcurrentHashMap<Stage, AtomicInteger>()
    val pool = Executors.newFixedThreadPool(16)
    val t0 = System.nanoTime()
    for ((i, stage, route) in plan) pool.execute {
        val result = runCatching { cycle(i, stage, route.first, route.second) }.getOrElse { "exception $it" }
        if (result != null) failures[i] = "$stage ${route.first}: $result"
        byStage.getOrPut(stage) { AtomicInteger() }.incrementAndGet()
    }
    pool.shutdown()
    check(pool.awaitTermination(15, TimeUnit.MINUTES))
    val secs = (System.nanoTime() - t0) / 1e9
    println("QA-23 cycles by first-attempt failure: " + Stage.entries.joinToString { "$it ${byStage[it]?.get() ?: 0}" })
    println("QA-23 routes: " + MODES.joinToString { (m, _) -> "$m ${plan.count { it.third.first == m }}" })
    failures.entries.sortedBy { it.key }.take(10).forEach { println("QA-23 FAIL cycle ${it.key}: ${it.value}") }
    check(failures.isEmpty()) { "${failures.size} of 1000 cycles failed" }
    val recoverable = plan.count { it.second.retried }
    println("QA-23 PASS: 1000/1000 cycles in %.1f s; $recoverable recovered on the second attempt with the right reason, ".format(secs) +
        "${1000 - recoverable} terminal results never retried; no stale output accepted data; every transport closed")
    println("QA-23 LIMITATION: scripted transports (FakeTransport) behind the real SDK endpoint and session; no real USB, " +
        "socket or Wi-Fi link drops (QA-13 and QA-19 D cover loopback reconnects); no physical vehicle")
}
