package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/*
 * QA-30 short stress on the public SDK route (Routes.debug, loopback TCP). Three lanes run side by side for
 * QA30_SECONDS (default 300). Each lane is an app that streams 30 fps video and 10 ms PCM audio to the current Output,
 * and a head unit that reads with the production FrameParser and sends touches. Sessions last 20-60 s. Every 1-3 s a
 * lane injects one seeded fault:
 *   drop      the head unit closes the link (the SDK must reconnect)
 *   garbage   random bytes from the head unit between valid messages
 *   pause     VIDEO_ENCODER_PAUSE, then VIDEO_ENCODER_START 0.2-1 s later
 *   stall     the head unit stops reading for 0.3-1.5 s
 *   restart   the app closes the session and starts a new one
 *   unknown   a burst of unknown and malformed messages
 * After each fault the lane requires media to flow again: at least 10 new video frames at the head unit within 5 s.
 * A heap-after-GC, thread and fd sample is taken every 15 s. Criteria: no unrecovered fault, no session that ends by
 * itself, every close finishes within 5 s, no uncaught exception and no listener error; the heap of the last third
 * within 16 MB of the first third; threads and fds back to the baseline once every lane has stopped.
 */

private val CSD = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

private fun frame(key: Boolean, size: Int): ByteArray {
    val f = ByteArray(size)
    var o = 0
    if (key) for (b in CSD) f[o++] = b
    f[o + 3] = 1; f[o + 4] = if (key) 0x65 else 0x41; f[o + 5] = 0x88.toByte()
    return f
}

private class Failures {
    val list = CopyOnWriteArrayList<String>()
    fun add(s: String) { if (list.size < 50) list += s; println("QA-30 FAIL: $s") }
}

private class HeadUnit(val name: String) : AutoCloseable {
    val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8) }
    val link = AtomicReference<Socket?>()
    val video = AtomicLong()
    val audioBytes = AtomicLong()
    val links = AtomicLong()
    @Volatile var stallUntil = 0L

    init {
        Thread({
            try {
                while (true) {
                    val s = server.accept()
                    s.tcpNoDelay = true
                    links.incrementAndGet()
                    link.getAndSet(s)?.let { runCatching { it.close() } }
                    Thread({ read(s) }, "qa30-hu-read").apply { isDaemon = true; start() }
                    runCatching {
                        cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                        cmd(s, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
                        cmd(s, MsgType.VIDEO_ENCODER_START)
                    }
                }
            } catch (_: IOException) {
            }
        }, "qa30-accept").apply { isDaemon = true; start() }
    }

    private fun read(s: Socket) {
        val parser = FrameParser()
        val b = ByteArray(65536)
        runCatching {
            while (true) {
                while (System.nanoTime() < stallUntil) Thread.sleep(5)
                val n = s.getInputStream().read(b)
                if (n < 0) break
                parser.feed(b, 0, n) { ch, inner ->
                    when (ch) {
                        Channel.VIDEO -> if (Wire.parseData(inner)?.type == MsgType.VIDEO_DATA) video.incrementAndGet()
                        Channel.MEDIA -> audioBytes.addAndGet(inner.size.toLong())
                    }
                }
            }
        }
        runCatching { s.close() }
    }

    fun cmd(s: Socket, type: Int, body: ByteArray? = null, channel: Int = Channel.CMD) = synchronized(s) {
        for (p in Wire.writeSequence(channel, Wire.cmdInner(type, body))) s.getOutputStream().write(p)
        s.getOutputStream().flush()
    }

    fun raw(s: Socket, bytes: ByteArray) = synchronized(s) { s.getOutputStream().write(bytes); s.getOutputStream().flush() }

    override fun close() { runCatching { server.close() }; link.getAndSet(null)?.let { runCatching { it.close() } } }
}

/** One app with its own head unit: sessions, a media producer, touches and faults, all on [seed]. */
private class Lane(val id: Int, seed: Long, val routes: Routes, val failures: Failures) {
    val r = Random(seed)
    val hu = HeadUnit("lane$id")
    val faults = LinkedHashMap<String, Int>()
    val recoveryMs = ArrayList<Double>()
    val touches = AtomicLong()
    val callbackErrors = AtomicLong()
    var sessions = 0
    @Volatile var output: Output? = null
    @Volatile var keyWanted = true
    @Volatile var session: ProjectionSession? = null
    val ended = ConcurrentLinkedQueue<Event>()

    val listener = object : Listener {
        override fun onEvent(event: Event) {
            if (event.phase == Phase.PAUSED || event.phase == Phase.RETRYING || event.phase == Phase.CLOSED) output = null
            if (event.phase == Phase.CLOSED) ended += event
        }
        override fun onStream(output: Output) { keyWanted = true; this@Lane.output = output }
        override fun onKeyFrameRequest() { keyWanted = true }
        override fun onTouch(touch: Touch) { touches.incrementAndGet() }
    }

    @Volatile var running = true
    val producer = Thread({
        var tick = 0L
        val start = System.nanoTime()
        var current: Output? = null
        while (running) {
            val out = output
            if (out != null) {
                if (out !== current) { current = out; out.configure(CSD) }
                val pts = (System.nanoTime() - start) / 1000
                if (tick % 3 == 0L) {
                    val key = keyWanted || tick % 90 == 0L
                    if (out.video(frame(key, if (key) 24_000 else 6_000 + (tick % 7).toInt() * 500), pts, key) && key) keyWanted = false
                }
                if (out.format.audio == Audio.PCM16_LE) out.audio(ByteArray(out.format.sampleRate / 100 * 4), pts)
            }
            tick++
            Thread.sleep(10)
        }
    }, "qa30-app-$id").apply { isDaemon = true }

    fun open() {
        sessions++
        session = ProjectionSession(routes.debug(Mode.USB_DEBUGGING, hu.server.localPort), listener, retries = 2).start()
    }

    fun close(why: String) {
        val s = session ?: return
        s.close()
        callbackErrors.addAndGet(s.diagnostics().callbackErrors)
        if (!s.awaitClosed(5_000)) failures.add("lane $id: close after $why took over 5 s")
        val e = ended.poll()
        if (e == null || e.reason != Reason.CANCELLED) failures.add("lane $id: session ended with $e instead of CANCELLED")
        check(ended.isEmpty())
        output = null
        session = null
    }

    /** Waits for 10 new frames at the head unit; returns ms or null. */
    fun flows(from: Long, timeoutMs: Long = 5_000): Double? {
        val base = hu.video.get()
        while (System.nanoTime() - from < timeoutMs * 1_000_000) {
            if (hu.video.get() >= base + 10) return (System.nanoTime() - from) / 1e6
            ended.peek()?.let { return null }
            Thread.sleep(2)
        }
        return null
    }

    fun touch() {
        val s = hu.link.get() ?: return
        runCatching {
            for (a in listOf(0, 2, 1)) hu.cmd(s, MsgType.TOUCH_ACTION, PbWriter().int32(1, a).int32(2, r.nextInt(1280)).int32(3, r.nextInt(720)).toByteArray(), Channel.TOUCH)
        }
    }

    fun fault() {
        val kind = listOf("drop", "drop", "garbage", "pause", "stall", "restart", "unknown").random(r)
        faults.merge(kind, 1, Int::plus)
        val s = hu.link.get()
        val t = System.nanoTime()
        when (kind) {
            "drop" -> s?.close()
            "garbage" -> s?.let { runCatching { hu.raw(it, r.nextBytes(16 + r.nextInt(400))) } }
            "pause" -> s?.let {
                runCatching { hu.cmd(it, MsgType.VIDEO_ENCODER_PAUSE) }
                Thread.sleep(200L + r.nextInt(800))
                runCatching { hu.cmd(it, MsgType.VIDEO_ENCODER_START) }
            }
            "stall" -> hu.stallUntil = t + (300L + r.nextInt(1200)) * 1_000_000
            "restart" -> { close("restart"); open() }
            "unknown" -> s?.let { sock ->
                runCatching {
                    repeat(5) {
                        hu.cmd(sock, listOf(0x0001ABCD, MsgType.STATISTIC_INFO, MsgType.CAR_GPS, MsgType.HU_INFO, 0).random(r), r.nextBytes(r.nextInt(64)))
                    }
                }
            }
        }
        val start = if (kind == "pause" || kind == "stall") System.nanoTime() else t
        val ms = flows(start, if (kind == "stall") 7_000 else 5_000)
        if (ms == null) failures.add("lane $id: media did not flow again after $kind (session ${ended.peek() ?: "open"}, links ${hu.links.get()})")
        else recoveryMs += ms
    }

    fun run(untilNs: Long) {
        producer.start()
        open()
        if (flows(System.nanoTime()) == null) failures.add("lane $id: first session never played")
        var sessionEnd = System.nanoTime() + (20_000L + r.nextInt(40_000)) * 1_000_000
        while (System.nanoTime() < untilNs && failures.list.isEmpty()) {
            val next = System.nanoTime() + (1_000L + r.nextInt(2_000)) * 1_000_000
            while (System.nanoTime() < next) { touch(); Thread.sleep(100) }
            ended.peek()?.let { failures.add("lane $id: session ended by itself: $it"); return }
            if (System.nanoTime() > sessionEnd) {
                close("session end"); open()
                if (flows(System.nanoTime()) == null) failures.add("lane $id: new session never played")
                sessionEnd = System.nanoTime() + (20_000L + r.nextInt(40_000)) * 1_000_000
            } else fault()
        }
    }

    fun stop() {
        if (session != null && ended.isEmpty()) close("stop") else session?.close()
        running = false
        producer.join(2_000)
        hu.close()
    }
}

private class Sample(val atS: Double, val heap: Long, val threads: Int, val fds: Int)

private fun fds() = File("/proc/self/fd").list()?.size ?: -1

private fun sample(t0: Long): Sample {
    repeat(3) { System.gc(); Thread.sleep(50) }
    val rt = Runtime.getRuntime()
    return Sample((System.nanoTime() - t0) / 1e9, rt.totalMemory() - rt.freeMemory(), ManagementFactory.getThreadMXBean().threadCount, fds())
}

private fun settle(base: Sample, t0: Long): Sample {
    val deadline = System.nanoTime() + 5_000_000_000L
    var s = sample(t0)
    while ((s.threads > base.threads || s.fds > base.fds) && System.nanoTime() < deadline) { Thread.sleep(100); s = sample(t0) }
    return s
}

fun main() {
    val seconds = System.getenv("QA30_SECONDS")?.toLong() ?: 300L
    val seed = System.getenv("QA30_SEED")?.toLong() ?: 30L
    val rt = ManagementFactory.getRuntimeMXBean()
    println("QA-30 runner: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, ${Runtime.getRuntime().availableProcessors()} CPUs, " +
        "${rt.vmName} ${rt.vmVersion}; ${seconds} s, 3 lanes, seed $seed; Routes.debug on loopback, no encryption")
    val uncaught = CopyOnWriteArrayList<String>()
    Thread.setDefaultUncaughtExceptionHandler { t, e -> uncaught += "${t.name}: $e" }
    val failures = Failures()
    val routes = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), 5_000)
    // Warm-up: loads classes and the JVM's own network fds before the baseline is taken.
    Lane(0, seed, routes, failures).apply { run(System.nanoTime() + 3_000_000_000L); stop() }
    val t0 = System.nanoTime()
    val base = sample(t0)
    Thread.sleep(500)
    val lanes = (1..3).map { Lane(it, seed * 31 + it, routes, failures) }
    val until = t0 + seconds * 1_000_000_000L
    val threads = lanes.map { l -> Thread({ runCatching { l.run(until) }.onFailure { failures.add("lane ${l.id} threw $it") } }, "qa30-lane-${l.id}").apply { start() } }
    val samples = ArrayList<Sample>()
    while (threads.any { it.isAlive }) {
        threads.first { it.isAlive }.join(15_000)
        if (threads.any { it.isAlive }) samples += sample(t0).also {
            println("QA-30 t=%4.0f s heap %6.1f MB threads %3d fds %3d video %s".format(it.atS, it.heap / 1e6, it.threads, it.fds,
                lanes.joinToString("/") { l -> l.hu.video.get().toString() }))
        }
    }
    lanes.forEach { it.stop() }
    val after = settle(base, t0)

    for (l in lanes) {
        val rec = l.recoveryMs.sorted()
        println("QA-30 lane ${l.id}: ${l.sessions} sessions, ${l.hu.links.get()} links, faults ${l.faults}, video ${l.hu.video.get()} frames, " +
            "audio ${l.hu.audioBytes.get() / 1_000_000} MB, touches ${l.touches.get()}; recovery P50 %.0f ms, max %.0f ms".format(
                rec.getOrElse(rec.size / 2) { 0.0 }, rec.lastOrNull() ?: 0.0))
    }
    if (samples.size >= 6) {
        val third = samples.size / 3
        val first = samples.take(third).map { it.heap }.sorted()[third / 2]
        val last = samples.takeLast(third).map { it.heap }.sorted()[third / 2]
        println("QA-30 heap after GC: first third median %.1f MB, last third median %.1f MB".format(first / 1e6, last / 1e6))
        if (last - first > 16_000_000) failures.add("heap grew by ${(last - first) / 1_000_000} MB")
    } else failures.add("too few samples (${samples.size}); run at least 90 s")
    println("QA-30 baseline threads ${base.threads} fds ${base.fds}; after stop threads ${after.threads} fds ${after.fds}")
    if (after.threads > base.threads) failures.add("threads ${base.threads} -> ${after.threads}: " +
        Thread.getAllStackTraces().keys.map { it.name }.sorted().joinToString())
    if (after.fds > base.fds) failures.add("fds ${base.fds} -> ${after.fds}")
    uncaught.forEach { failures.add("uncaught $it") }
    val errors = lanes.sumOf { it.callbackErrors.get() }
    if (errors > 0) failures.add("listener errors $errors")
    check(failures.list.isEmpty()) { "QA-30 failed: " + failures.list.joinToString("; ") }
    val total = lanes.sumOf { it.faults.values.sum() }
    println("QA-30 PASS: $total faults across 3 lanes in $seconds s, every one recovered; no session ended by itself; " +
        "no uncaught exception; heap flat; threads and fds back to baseline")
    println("QA-30 LIMITATION: loopback on one machine, synthetic media, no encryption; a short stress, not 2 h / 8 h endurance")
}
