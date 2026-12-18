package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/*
 * QA-24 concurrency: 1,000 seeded races between the app closing a projection and everything else that runs at the
 * same time, through the real SDK endpoint, ProjectionSession, CarLifeSession and a loopback StreamTransport.
 * The close comes (from one to three threads at once) at a seeded moment in one of these stages:
 *  - STARTUP: right after start(), before or while the route opens;
 *  - OPENING: while the route is still connecting;
 *  - NEGOTIATING: the link is up, the head unit has not greeted yet;
 *  - AUTH: the head unit has greeted and its authentication result is on the way;
 *  - MEDIA: while playing, with two threads pushing video and audio through the Output;
 *  - BACKOFF: the first attempt was lost and the session waits before retrying.
 * Criteria: the session ends CANCELLED within 3 s with exactly one CLOSED event and nothing after it; every socket
 * the route opened is closed and every transport made from one is released exactly once; no uncaught exception on any thread; no listener error; media calls
 * after the close return false instead of throwing.
 */

private enum class Stage { STARTUP, OPENING, NEGOTIATING, AUTH, MEDIA, BACKOFF }

private val IDR = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
    0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0, 0x11)
private val P = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0, 0x22)

private val uncaught = AtomicInteger()
private val linksOpened = AtomicInteger()
private val mediaSent = AtomicInteger()
private val retriesSeen = AtomicInteger()

/** A head unit on loopback: accepts the phone, drains what it sends, and speaks when told to. */
private class HeadUnit : AutoCloseable {
    val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4) }
    val sockets = CopyOnWriteArrayList<Socket>()
    @Volatile var script: (Socket, Int) -> Unit = { _, _ -> }

    init {
        Thread({
            try {
                while (true) {
                    val s = server.accept()
                    sockets += s
                    val n = sockets.size
                    Thread({ runCatching { val b = ByteArray(16384); while (s.getInputStream().read(b) >= 0) Unit } }, "qa24-drain").apply { isDaemon = true; start() }
                    Thread({ runCatching { script(s, n) } }, "qa24-hu").apply { isDaemon = true; start() }
                }
            } catch (_: IOException) {
            }
        }, "qa24-accept").apply { isDaemon = true; start() }
    }

    override fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }
}

private fun cmd(s: Socket, type: Int, body: ByteArray? = null) = synchronized(s) {
    for (part in Wire.writeSequence(Channel.CMD, Wire.cmdInner(type, body))) s.getOutputStream().write(part)
    s.getOutputStream().flush()
}

private fun cycle(seed: Int, stage: Stage, closers: Int): String? {
    val random = Random(seed)
    val hu = HeadUnit()
    val opened = AtomicInteger()
    val releases = ConcurrentHashMap<Int, AtomicInteger>()
    val events = CopyOnWriteArrayList<Event>()
    val outputs = CopyOnWriteArrayList<Output>()
    val phoneSockets = CopyOnWriteArrayList<Socket>()
    val connecting = CountDownLatch(1)
    val greeted = CountDownLatch(1)
    val firstLost = CountDownLatch(1)
    try {
        hu.script = { s, n ->
            when (stage) {
                Stage.STARTUP, Stage.OPENING, Stage.NEGOTIATING -> Unit
                Stage.AUTH -> {
                    cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                    greeted.countDown()
                    Thread.sleep(random.nextLong(0, 3))
                    cmd(s, MsgType.HU_AUTHEN_RESULT, byteArrayOf(8, 1))
                }
                Stage.MEDIA -> {
                    cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                    cmd(s, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
                    cmd(s, MsgType.VIDEO_ENCODER_START)
                }
                Stage.BACKOFF -> if (n == 1) { cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0)); s.close() }
            }
        }
        val endpoint = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), 2_000).endpoint(Mode.USB_DEBUGGING) { run ->
            val id = opened.incrementAndGet()
            connecting.countDown()
            if (stage == Stage.OPENING) Thread.sleep(random.nextLong(0, 20))
            val socket = Socket()
            phoneSockets += socket
            run.own { socket.close() } // as Routes.debug does: a close while connecting aborts the connect
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), hu.server.localPort), 2_000)
            val count = AtomicInteger()
            // A close during the connect can leave the socket closed when connect returns: getting its streams then
            // throws, and the socket was released by the attempt (run.own above). Count only links that became a
            // transport.
            StreamTransport(socket.getInputStream(), socket.getOutputStream(), TransportKind.TCP_STREAM,
                closeAction = { count.incrementAndGet(); socket.close() }).also {
                releases[id] = count
                linksOpened.incrementAndGet()
            }
        }
        val session = ProjectionSession(endpoint, object : Listener {
            override fun onEvent(event: Event) {
                events += event
                if (event.phase == Phase.RETRYING) firstLost.countDown()
            }
            override fun onStream(output: Output) { outputs += output }
        }, retries = 2)
        session.start()
        val media = ArrayList<Thread>()
        when (stage) {
            Stage.STARTUP -> Thread.sleep(random.nextLong(0, 2))
            Stage.OPENING -> { connecting.await(2, TimeUnit.SECONDS); Thread.sleep(random.nextLong(0, 15)) }
            Stage.NEGOTIATING -> {
                val end = System.nanoTime() + 2_000_000_000L
                while (events.none { it.phase == Phase.NEGOTIATING } && System.nanoTime() < end) Thread.sleep(1)
                Thread.sleep(random.nextLong(0, 5))
            }
            Stage.AUTH -> { greeted.await(2, TimeUnit.SECONDS); Thread.sleep(random.nextLong(0, 3)) }
            Stage.MEDIA -> {
                val end = System.nanoTime() + 2_000_000_000L
                while (outputs.isEmpty() && System.nanoTime() < end) Thread.sleep(1)
                if (outputs.isEmpty()) return "never played"
                val out = outputs.first()
                media += Thread {
                    var pts = 0L
                    var key = true
                    while (true) {
                        val ok = out.video(if (key) IDR else P, pts, key)
                        if (ok) mediaSent.incrementAndGet()
                        key = false
                        pts += 33_000
                        if (!ok && !out.active) break
                    }
                }
                media += Thread {
                    var pts = 0L
                    while (true) {
                        val ok = out.audio(ByteArray(1920), pts)
                        if (ok) mediaSent.incrementAndGet()
                        pts += 10_000
                        if (!ok && !out.active) break
                    }
                }
                media.forEach { it.start() }
                Thread.sleep(random.nextLong(5, 30))
            }
            Stage.BACKOFF -> { firstLost.await(3, TimeUnit.SECONDS); Thread.sleep(random.nextLong(0, 200)) }
        }
        val go = CountDownLatch(1)
        val threads = List(closers) { Thread { go.await(); session.close() } }
        threads.forEach { it.start() }
        go.countDown()
        threads.forEach { it.join(3_000) }
        if (!session.awaitClosed(3_000)) return "close did not finish within 3 s"
        media.forEach { it.join(3_000) }
        if (media.any { it.isAlive }) return "a media thread is still running after the close"
        Thread.sleep(20)
        val closedEvents = events.count { it.phase == Phase.CLOSED }
        if (closedEvents != 1 || events.last().phase != Phase.CLOSED) return "CLOSED events $closedEvents, last ${events.last()}"
        if (events.last().reason != Reason.CANCELLED) return "ended ${events.last().reason}"
        val bad = releases.filterValues { it.get() != 1 }
        if (bad.isNotEmpty()) return "links released ${bad.mapValues { it.value.get() }} times"
        if (phoneSockets.any { !it.isClosed }) return "a socket the route opened is still open"
        if (session.diagnostics().callbackErrors != 0L) return "listener errors"
        if (outputs.any { it.active || it.video(IDR, 0, true) || it.audio(ByteArray(4), 0) }) return "output alive after close"
        if (events.any { it.phase == Phase.RETRYING }) retriesSeen.incrementAndGet()
        if (stage == Stage.BACKOFF && opened.get() > 1 && events.none { it.phase == Phase.RETRYING }) return "no retry seen"
        return null
    } finally {
        hu.close()
    }
}

fun main() {
    Thread.setDefaultUncaughtExceptionHandler { t, e -> uncaught.incrementAndGet(); System.err.println("uncaught on ${t.name}: $e") }
    val random = Random(24)
    val plan = List(1_000) { i -> Triple(i, Stage.entries[random.nextInt(Stage.entries.size)], 1 + random.nextInt(3)) }
    val failures = ConcurrentHashMap<Int, String>()
    val pool = Executors.newFixedThreadPool(16)
    val t0 = System.nanoTime()
    for ((i, stage, closers) in plan) pool.execute {
        val result = runCatching { cycle(24_000 + i, stage, closers) }.getOrElse { "exception $it" }
        if (result != null) failures[i] = "$stage x$closers: $result"
    }
    pool.shutdown()
    check(pool.awaitTermination(15, TimeUnit.MINUTES))
    Thread.sleep(200)
    val secs = (System.nanoTime() - t0) / 1e9
    println("QA-24 races by stage: " + Stage.entries.joinToString { s -> "$s ${plan.count { it.second == s }}" } +
        "; closing threads 1/2/3: " + (1..3).joinToString("/") { c -> "${plan.count { it.third == c }}" })
    failures.entries.sortedBy { it.key }.take(10).forEach { println("QA-24 FAIL race ${it.key}: ${it.value}") }
    check(failures.isEmpty()) { "${failures.size} of 1000 races failed" }
    check(uncaught.get() == 0) { "${uncaught.get()} uncaught exceptions" }
    println("QA-24 PASS: 1000/1000 races in %.1f s; every session ended CANCELLED with one CLOSED event, ".format(secs) +
        "all ${linksOpened.get()} links released exactly once, ${mediaSent.get()} media packets sent before the closes, ${retriesSeen.get()} closes after a retry, 0 uncaught exceptions, 0 listener errors, no output alive after close")
    println("QA-24 LIMITATION: loopback TCP stream route (USB debugging) with a scripted head unit; the other routes share " +
        "the endpoint and session code but their transports are not raced here; seeded timing explores, not proves, " +
        "interleavings; no physical device")
}
