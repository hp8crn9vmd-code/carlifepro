package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.*
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/*
 * QA-27 resource leak. Owned resources are counted before and after sessions through the public SDK routes:
 *  - USB debugging (one TCP stream), wireless to a known peer (six sockets, Tcp6Listener), and wireless on a LAN with
 *    the hotspot beacon (six sockets, beacon and probe UDP sockets and their threads);
 *  - for each route: a normal session closed by the app, MD_EXIT from the head unit, the head unit dropping the link,
 *    no greeting (setup deadline), and the app cancelling during setup; 10 cycles each.
 * After each cycle, within a 2 s cleanup bound: no thread the library owns (carlife-*, tcp6-*, carlifepro-*) is alive.
 * At the end: open file descriptors (sockets included) and live threads are back at the baseline taken after warm-up.
 */

private val OWNED = listOf("carlife-", "tcp6-", "carlifepro-")
private val LOOP = InetAddress.getLoopbackAddress() as Inet4Address

private fun ownedThreads(): List<String> = Thread.getAllStackTraces().keys.filter { t -> t.isAlive && OWNED.any { t.name.startsWith(it) } }.map { it.name }
private val seenWhileRunning = java.util.concurrent.ConcurrentHashMap<Route, MutableSet<String>>()
private val peakFds = java.util.concurrent.ConcurrentHashMap<Route, Int>()
private fun fds(): Int = File("/proc/self/fd").list()?.size ?: -1
private fun threads(): Int = ManagementFactory.getThreadMXBean().threadCount

private enum class Route { DEBUG, WIRELESS_PEER, WIRELESS_LAN }
private enum class Ending { APP_CLOSE, MD_EXIT, LINK_DROP, NO_GREETING, CANCEL_IN_SETUP }

/** The head unit side of one link: a stream socket, or the six channel sockets of the wireless transport. */
private class HuLink(val sockets: Map<Int, Socket>, val stream: Boolean) : AutoCloseable {
    init {
        for (s in sockets.values) Thread({ runCatching { val b = ByteArray(65536); while (s.getInputStream().read(b) >= 0) Unit } }, "qa27-drain")
            .apply { isDaemon = true; start() }
    }
    fun cmd(type: Int, body: ByteArray? = null) {
        val s = sockets.getValue(Channel.CMD)
        synchronized(s) {
            val inner = Wire.cmdInner(type, body)
            if (stream) for (p in Wire.writeSequence(Channel.CMD, inner)) s.getOutputStream().write(p) else s.getOutputStream().write(inner)
            s.getOutputStream().flush()
        }
    }
    fun play() {
        cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        cmd(MsgType.VIDEO_ENCODER_START)
    }
    override fun close() = sockets.values.forEach { runCatching { it.close() } }
}

private fun connectWireless(): HuLink {
    val end = System.nanoTime() + 3_000_000_000L
    while (true) {
        try {
            val socks = Tcp6Ports.DEFAULT.mapValues { (_, port) -> Socket().apply { connect(InetSocketAddress(LOOP, port), 1_000) } }
            return HuLink(socks, stream = false)
        } catch (e: IOException) {
            if (System.nanoTime() > end) throw e
            Thread.sleep(20)
        }
    }
}

private fun cycle(route: Route, ending: Ending, debugServer: ServerSocket) {
    val routes = Routes(SessionConfig(DeviceInfo(), contentEncryption = false), if (ending == Ending.NO_GREETING) 1_000 else 5_000)
    val endpoint = when (route) {
        Route.DEBUG -> routes.debug(Mode.USB_DEBUGGING, debugServer.localPort)
        Route.WIRELESS_PEER -> routes.wireless(LOOP, LOOP)
        Route.WIRELESS_LAN -> routes.wireless(LanIface("lo", LOOP, 8, InetAddress.getByName("127.255.255.255") as Inet4Address)) { true }
    }
    val outputs = CopyOnWriteArrayList<Output>()
    val events = CopyOnWriteArrayList<Event>()
    val session = ProjectionSession(endpoint, object : Listener {
        override fun onEvent(event: Event) { events += event }
        override fun onStream(output: Output) { outputs += output }
    }, retries = 0).start()
    var hu: HuLink? = null
    try {
        if (ending == Ending.CANCEL_IN_SETUP && route != Route.DEBUG) {
            Thread.sleep(100) // listening, nobody connected
        } else {
            hu = if (route == Route.DEBUG) HuLink(mapOf(Channel.CMD to debugServer.accept()), stream = true) else connectWireless()
            when (ending) {
                Ending.NO_GREETING -> Unit
                Ending.CANCEL_IN_SETUP -> hu.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                else -> {
                    hu.play()
                    val end = System.nanoTime() + 5_000_000_000L
                    while (outputs.isEmpty()) { check(System.nanoTime() < end) { "$route never played: ${session.state}" }; Thread.sleep(2) }
                    val out = outputs.first()
                    seenWhileRunning.getOrPut(route) { java.util.concurrent.ConcurrentSkipListSet() } += ownedThreads().map { it.replace(Regex("-\\d+$"), "-N") }
                    peakFds.merge(route, fds(), ::maxOf)
                    repeat(60) { i ->
                        out.video(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0, 0, 0, 1, if (i == 0) 0x65 else 0x41, 0x88.toByte()), i * 33_333L, i == 0)
                        out.audio(ByteArray(1920), i * 33_333L)
                    }
                    when (ending) {
                        Ending.MD_EXIT -> hu.cmd(MsgType.MD_EXIT)
                        Ending.LINK_DROP -> hu.close()
                        else -> Unit
                    }
                }
            }
        }
        if (ending == Ending.APP_CLOSE || ending == Ending.CANCEL_IN_SETUP) session.close()
        check(session.awaitClosed(5_000)) { "$route $ending: did not end (${session.state})" }
        val want = when (ending) {
            Ending.APP_CLOSE, Ending.CANCEL_IN_SETUP -> Reason.CANCELLED
            Ending.MD_EXIT -> Reason.DISCONNECTED
            Ending.LINK_DROP -> Reason.LOST
            Ending.NO_GREETING -> Reason.TIMEOUT
        }
        check(session.state.reason == want) { "$route $ending ended ${session.state.reason}, expected $want" }
    } finally {
        session.close()
        hu?.close()
    }
    val end = System.nanoTime() + 2_000_000_000L
    while (ownedThreads().isNotEmpty()) {
        check(System.nanoTime() < end) { "$route $ending: library threads still alive 2 s after the end: ${ownedThreads()}" }
        Thread.sleep(10)
    }
}

fun main() {
    val debugServer = ServerSocket().apply { bind(InetSocketAddress(LOOP, 0), 4) }
    // Warm-up: class loading, JIT and JVM housekeeping threads, one cycle of every route.
    for (r in Route.entries) cycle(r, Ending.APP_CLOSE, debugServer)
    Thread.sleep(500)
    val fd0 = fds()
    val th0 = threads()
    println("QA-27 baseline after warm-up: $fd0 open file descriptors, $th0 live threads, owned threads ${ownedThreads()}")
    var n = 0
    for (route in Route.entries) for (ending in Ending.entries) {
        repeat(10) { cycle(route, ending, debugServer); n++ }
        println("QA-27 $route $ending: 10/10 ended as expected, no library thread alive after cleanup; fds ${fds()}, threads ${threads()}")
    }
    Thread.sleep(500)
    val fd1 = fds()
    val th1 = threads()
    println("QA-27 after $n cycles: $fd1 open file descriptors (baseline $fd0), $th1 live threads (baseline $th0)")
    for (r in Route.entries) println("QA-27 $r while playing: library threads ${seenWhileRunning[r]}, up to ${peakFds[r]} file descriptors")
    check(fd1 <= fd0) { "${fd1 - fd0} file descriptors leaked" }
    check(th1 <= th0) { "${th1 - th0} threads leaked" }
    debugServer.close()
    println("QA-27 PASS: $n cycles over 3 routes and 5 endings; owned threads gone within 2 s every time; file descriptors and threads back to baseline")
    println("QA-27 LIMITATION: desktop JVM on loopback; Android MediaCodec, VirtualDisplay, AudioRecord and USB accessory " +
        "descriptors are not exercised (ScreenCapture needs a device, QA-34); the USB route shares the stream transport tested here")
}
