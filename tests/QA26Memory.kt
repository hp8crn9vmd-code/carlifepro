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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/*
 * QA-26 memory leak. Budgets are declared before the run:
 *  A. 400 projection cycles through the public SDK route (Routes.debug over loopback) against a head unit that greets,
 *     starts the video, sends touches and keys; each cycle sends 300 video frames and 300 audio packets and closes.
 *     After 40 warm-up cycles the heap is measured after a full GC every 40 cycles (10 quiescent points).
 *     Budget: least-squares growth <= 1 KiB per cycle, and the last point <= the first + 4 MiB.
 *  B. One session that streams 36,000 frames (20 minutes of 30 fps) and 36,000 audio packets, measured every 3,600.
 *     Budget: growth <= 2 KiB per 1,000 frames, and the last point <= the first + 4 MiB.
 *  C. Live threads at every quiescent point return to the warm-up level (+2 for JVM housekeeping).
 * The series are written to qa26-memory.csv (point, cycles or frames, heap bytes, RSS kB, threads) and printed.
 */

private const val KIB = 1024L
private const val MIB = 1024L * 1024L

private val SPS = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
private fun frame(key: Boolean, size: Int): ByteArray {
    val f = ByteArray(size)
    f[3] = 1; f[4] = if (key) 0x65 else 0x41; f[5] = 0x88.toByte()
    return if (key) SPS + f else f
}

private fun cmd(s: Socket, type: Int, channel: Int = Channel.CMD, body: ByteArray? = null) = synchronized(s) {
    for (part in Wire.writeSequence(channel, Wire.cmdInner(type, body))) s.getOutputStream().write(part)
    s.getOutputStream().flush()
}

/** Head unit on loopback: greets, starts video, then sends touches and keys while it drains what the phone sends. */
private class HeadUnit : AutoCloseable {
    val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8) }
    @Volatile var current: Socket? = null

    init {
        Thread({
            try {
                while (true) {
                    val s = server.accept()
                    current = s
                    Thread({ runCatching { val b = ByteArray(65536); while (s.getInputStream().read(b) >= 0) Unit } }, "qa26-drain")
                        .apply { isDaemon = true; start() }
                    runCatching {
                        cmd(s, MsgType.HU_PROTOCOL_VERSION, body = Msgs.protocolVersion(2, 0))
                        cmd(s, MsgType.STATISTIC_INFO, body = PbWriter().string(1, "qa").string(2, "2.0").int32(3, 1).string(4, "12345678").toByteArray())
                        cmd(s, MsgType.VIDEO_ENCODER_INIT, body = Msgs.videoEncoderInfo(1280, 720, 30))
                        cmd(s, MsgType.VIDEO_ENCODER_START)
                    }
                }
            } catch (_: IOException) {
            }
        }, "qa26-accept").apply { isDaemon = true; start() }
    }

    fun touchAndKey(i: Int) = current?.let { s ->
        runCatching {
            cmd(s, MsgType.TOUCH_ACTION, Channel.TOUCH, PbWriter().int32(1, 2).int32(2, i % 1280).int32(3, i % 720).toByteArray())
            if (i % 10 == 0) cmd(s, MsgType.TOUCH_CAR_HARD_KEY_CODE, Channel.TOUCH, PbWriter().int32(1, 1 + i % 0x30).toByteArray())
        }
    }

    override fun close() { runCatching { server.close() }; runCatching { current?.close() } }
}

private class Sample(val label: String, val x: Long, val heap: Long, val rssKb: Long, val threads: Int)

private fun rssKb(): Long = runCatching {
    File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong()
}.getOrDefault(-1L)

private fun quiescent(label: String, x: Long): Sample {
    val mx = ManagementFactory.getMemoryMXBean()
    var heap = Long.MAX_VALUE
    repeat(5) {
        System.gc()
        Thread.sleep(150)
        heap = minOf(heap, mx.heapMemoryUsage.used)
    }
    return Sample(label, x, heap, rssKb(), ManagementFactory.getThreadMXBean().threadCount)
}

/** Least-squares slope of heap over x. */
private fun slope(p: List<Sample>): Double {
    val mx = p.map { it.x.toDouble() }.average()
    val my = p.map { it.heap.toDouble() }.average()
    val num = p.sumOf { (it.x - mx) * (it.heap - my) }
    val den = p.sumOf { (it.x - mx) * (it.x - mx) }
    return num / den
}

private fun oneCycle(hu: HeadUnit, routes: Routes, frames: Int, after: (Int) -> Unit = {}): Int {
    val outputs = CopyOnWriteArrayList<Output>()
    val session = ProjectionSession(routes.debug(Mode.USB_DEBUGGING, hu.server.localPort), object : Listener {
        override fun onStream(output: Output) { outputs += output }
    }, retries = 0).start()
    val end = System.nanoTime() + 5_000_000_000L
    while (outputs.isEmpty()) { check(System.nanoTime() < end) { "never played: ${session.state}" }; Thread.sleep(1) }
    val out = outputs.first()
    var sent = 0
    for (i in 0 until frames) {
        if (out.video(frame(i % 30 == 0, if (i % 30 == 0) 30_000 else 3_000), i * 33_333L, i % 30 == 0)) sent++
        out.audio(ByteArray(1920), i * 33_333L)
        if (i % 3 == 0) hu.touchAndKey(i)
        after(i)
        if (i % 30 == 29) Thread.sleep(2)
    }
    session.close()
    check(session.awaitClosed(5_000)) { "close did not finish" }
    return sent
}

fun main(args: Array<String>) {
    val csv = File(args.firstOrNull() ?: "qa26-memory.csv")
    val routes = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), 5_000)
    val series = ArrayList<Sample>()
    HeadUnit().use { hu ->
        // A. repeated cycles
        repeat(40) { oneCycle(hu, routes, 300) }
        Thread.sleep(500)
        val warm = quiescent("A", 40)
        series += warm
        var cycles = 40L
        var sentA = 0L
        val pointsA = arrayListOf(warm)
        repeat(9) {
            repeat(40) { sentA += oneCycle(hu, routes, 300); cycles++ }
            Thread.sleep(300)
            quiescent("A", cycles).also { series += it; pointsA += it }
        }
        val slopeA = slope(pointsA)
        val growA = pointsA.last().heap - pointsA.first().heap
        println("QA-26 A cycles: 400 projections (360 measured, $sentA frames sent); heap " +
            pointsA.joinToString(" ") { "${it.heap / KIB}K" } + "; slope %.0f B/cycle, last - first %d KiB".format(slopeA, growA / KIB))
        check(slopeA <= KIB) { "heap grows %.0f B per cycle".format(slopeA) }
        check(growA <= 4 * MIB) { "heap grew ${growA / KIB} KiB" }
        val threadsA = pointsA.map { it.threads }
        check(threadsA.all { it <= warm.threads + 2 }) { "threads $threadsA after warm-up ${warm.threads}" }
        println("QA-26 C threads at quiescent points: $threadsA (warm-up ${warm.threads})")

        // B. one long session
        val outputs = CopyOnWriteArrayList<Output>()
        val session = ProjectionSession(routes.debug(Mode.USB_DEBUGGING, hu.server.localPort), object : Listener {
            override fun onStream(output: Output) { outputs += output }
        }, retries = 0).start()
        val end = System.nanoTime() + 5_000_000_000L
        while (outputs.isEmpty()) { check(System.nanoTime() < end); Thread.sleep(1) }
        val out = outputs.first()
        val pointsB = ArrayList<Sample>()
        var sentB = 0
        for (i in 0 until 36_000) {
            if (out.video(frame(i % 30 == 0, if (i % 30 == 0) 30_000 else 3_000), i * 33_333L, i % 30 == 0)) sentB++
            out.audio(ByteArray(1920), i * 33_333L)
            if (i % 3 == 0) hu.touchAndKey(i)
            if (i % 30 == 29) Thread.sleep(1)
            if (i % 3_600 == 3_599) { Thread.sleep(200); quiescent("B", i + 1L).also { series += it; pointsB += it } }
        }
        session.close()
        check(session.awaitClosed(5_000))
        val slopeB = slope(pointsB) * 1000
        val growB = pointsB.last().heap - pointsB.first().heap
        println("QA-26 B long session: 36000 frames ($sentB sent) and 36000 audio packets; heap " +
            pointsB.joinToString(" ") { "${it.heap / KIB}K" } + "; slope %.0f B per 1000 frames, last - first %d KiB".format(slopeB, growB / KIB))
        check(slopeB <= 2 * KIB) { "heap grows %.0f B per 1000 frames".format(slopeB) }
        check(growB <= 4 * MIB) { "heap grew ${growB / KIB} KiB" }
    }
    Thread.sleep(500)
    val final = quiescent("end", 0)
    series += final
    csv.writeText("part,x,heap_bytes,rss_kb,threads\n" + series.joinToString("\n") { "${it.label},${it.x},${it.heap},${it.rssKb},${it.threads}" } + "\n")
    println("QA-26 series (${series.size} points) written to ${csv.name}:")
    csv.readLines().forEach { println("  $it") }
    println("QA-26 PASS: no sustained heap growth over 400 projection cycles or a 36,000-frame session; threads back to the warm-up level")
    println("QA-26 LIMITATION: JVM heap after full GC on a desktop JVM, loopback stream route, synthetic media; Android ART " +
        "heap, native codec and display buffers are not measured (QA-34); RSS is recorded, not judged (JIT and GC noise)")
}
