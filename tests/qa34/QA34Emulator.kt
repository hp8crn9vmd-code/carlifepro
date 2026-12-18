// QA-34 host side: a head unit on the host, reached by the app on the emulator through `adb reverse`, drives the
// consumer app (tests/qa32-consumer, test mode) through a real Android lifecycle and checks the projection after each
// step: launch, frames, touches, link loss, background, foreground, rotation (activity recreated), force stop.
import carlife.phone.protocol.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

const val PORT = 7300
const val APP = "demo.consumer"
val video = AtomicInteger()
val links = LinkedBlockingQueue<Socket>()
val closed = AtomicInteger()

fun adb(vararg args: String): String {
    val p = ProcessBuilder("adb", *args).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor(60, TimeUnit.SECONDS)) { "adb ${args.joinToString(" ")} hung" }
    return out
}

fun cmd(s: Socket, type: Int, body: ByteArray? = null, channel: Int = Channel.CMD) = synchronized(s) {
    for (p in Wire.writeSequence(channel, Wire.cmdInner(type, body))) s.getOutputStream().write(p)
    s.getOutputStream().flush()
}

fun serve(server: ServerSocket) = Thread({
    try {
        while (true) {
            val s = server.accept()
            s.tcpNoDelay = true
            Thread({
                val parser = FrameParser()
                val b = ByteArray(65536)
                runCatching {
                    while (true) {
                        val n = s.getInputStream().read(b)
                        if (n < 0) break
                        parser.feed(b, 0, n) { ch, inner ->
                            if (ch == Channel.VIDEO && Wire.parseData(inner)?.type == MsgType.VIDEO_DATA) video.incrementAndGet()
                        }
                    }
                }
                closed.incrementAndGet()
            }, "qa34-read").apply { isDaemon = true; start() }
            runCatching {
                cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                cmd(s, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
                cmd(s, MsgType.VIDEO_ENCODER_START)
            }
            links += s
        }
    } catch (_: IOException) {
    }
}, "qa34-accept").apply { isDaemon = true; start() }

fun flows(step: String, frames: Int = 30, ms: Long = 20_000) {
    val v0 = video.get()
    val end = System.currentTimeMillis() + ms
    while (video.get() < v0 + frames) {
        check(System.currentTimeMillis() < end) { "$step: only ${video.get() - v0} frames in $ms ms" }
        Thread.sleep(20)
    }
    println("QA-34 $step: ${video.get() - v0} frames arrived")
}

fun link(step: String): Socket = checkNotNull(links.poll(30, TimeUnit.SECONDS)) { "$step: the app did not connect" }

fun logcat() = adb("logcat", "-d", "-v", "brief")

fun main() {
    val api = adb("shell", "getprop", "ro.build.version.sdk").trim()
    println("QA-34 emulator API $api, ABI ${adb("shell", "getprop", "ro.product.cpu.abi").trim()}")
    val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 8) }
    serve(server)
    adb("reverse", "tcp:$PORT", "tcp:$PORT")
    adb("logcat", "-c")
    adb("shell", "settings", "put", "system", "accelerometer_rotation", "0")
    adb("shell", "settings", "put", "system", "user_rotation", "0")

    adb("shell", "am", "start", "-W", "-n", "$APP/.MainActivity", "--ei", "debugPort", "$PORT")
    var s = link("launch")
    flows("launch")

    repeat(5) { i ->
        cmd(s, MsgType.TOUCH_ACTION, PbWriter().int32(1, 0).int32(2, 100 + i).int32(3, 200).toByteArray(), Channel.TOUCH)
        cmd(s, MsgType.TOUCH_ACTION, PbWriter().int32(1, 1).int32(2, 100 + i).int32(3, 200).toByteArray(), Channel.TOUCH)
    }
    Thread.sleep(1500)
    val touches = logcat().lines().count { "QA32" in it && " touch " in it }
    check(touches >= 10) { "touches: $touches of 10 reached onTouch" }
    println("QA-34 touches: $touches of 10 reached the app's onTouch")

    s.close()
    s = link("reconnect after link loss")
    flows("reconnect after link loss")

    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    Thread.sleep(2000)
    flows("in the background (activity stopped, session kept)")
    adb("shell", "am", "start", "-W", "-n", "$APP/.MainActivity")
    flows("back in the foreground")

    val c0 = closed.get()
    adb("shell", "settings", "put", "system", "user_rotation", "1")
    s = link("rotation (activity recreated)")
    check(closed.get() > c0) { "rotation: the old session was not closed" }
    flows("rotation (activity recreated, old session closed, new one playing)")
    adb("shell", "settings", "put", "system", "user_rotation", "0")
    s = link("rotation back")
    flows("rotation back")

    val c1 = closed.get()
    adb("shell", "am", "force-stop", APP)
    val end = System.currentTimeMillis() + 10_000
    while (closed.get() == c1) { check(System.currentTimeMillis() < end) { "force stop: link not closed" }; Thread.sleep(20) }
    println("QA-34 force stop: the link closed")

    val log = logcat().lines()
    val crashes = log.filter { "FATAL EXCEPTION" in it || ("AndroidRuntime" in it && APP in it) || "ANR in $APP" in it }
    val playing = log.count { "QA32" in it && "event PLAYING" in it }
    val closedEvents = log.count { "QA32" in it && "event CLOSED" in it }
    println("QA-34 logcat: $playing PLAYING events, $closedEvents CLOSED events, ${crashes.size} crash or ANR lines")
    crashes.forEach { println("  $it") }
    check(crashes.isEmpty()) { "the app crashed" }
    check(playing >= 4) { "only $playing PLAYING events" }
    server.close()
    println("QA-34 PASS (API $api): launch, frames, touches, link loss, background, foreground, rotation and force stop on a real Android runtime")
}
