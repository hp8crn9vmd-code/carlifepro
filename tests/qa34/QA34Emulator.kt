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
const val CAPTURE = 7301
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

/** QA-35: the capture head unit records NAL unit types of the real encoder's frames. */
val nalTypes = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
val captured = AtomicInteger()
val captureLinks = LinkedBlockingQueue<Socket>()

fun serveCapture(server: ServerSocket) = Thread({
    try {
        while (true) {
            val s = server.accept()
            captureLinks += s
            Thread({
                val parser = FrameParser()
                val b = ByteArray(65536)
                runCatching {
                    while (true) {
                        val n = s.getInputStream().read(b)
                        if (n < 0) break
                        parser.feed(b, 0, n) { ch, inner ->
                            val d = Wire.parseData(inner)
                            if (ch == Channel.VIDEO && d?.type == MsgType.VIDEO_DATA) {
                                captured.incrementAndGet()
                                val a = d.data
                                for (i in 0 until a.size - 4) if (a[i].toInt() == 0 && a[i + 1].toInt() == 0 && a[i + 2].toInt() == 1) nalTypes += a[i + 3].toInt() and 0x1F
                            }
                        }
                    }
                }
            }, "qa35-read").apply { isDaemon = true; start() }
            runCatching {
                cmd(s, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
                cmd(s, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
                cmd(s, MsgType.VIDEO_ENCODER_START)
            }
        }
    } catch (_: IOException) {
    }
}, "qa35-accept").apply { isDaemon = true; start() }

/** Taps the consent dialog's button whose text is one of [labels] (case ignored); returns the label tapped. */
fun consent(labels: List<String>): String {
    val node = Regex("""<node [^>]*text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"""")
    val end = System.currentTimeMillis() + 30_000
    while (System.currentTimeMillis() < end) {
        adb("shell", "uiautomator", "dump", "/sdcard/qa35.xml")
        val xml = adb("shell", "cat", "/sdcard/qa35.xml")
        for (m in node.findAll(xml)) {
            val text = m.groupValues[1]
            if (labels.any { it.equals(text, ignoreCase = true) }) {
                val (x1, y1, x2, y2) = m.groupValues.drop(2).map { it.toInt() }
                adb("shell", "input", "tap", "${(x1 + x2) / 2}", "${(y1 + y2) / 2}")
                return text
            }
        }
        Thread.sleep(1000)
    }
    error("consent dialog with ${labels} not found")
}

fun waitLog(text: String, ms: Long = 20_000) {
    val end = System.currentTimeMillis() + ms
    while (logcat().lines().none { "QA32" in it && text in it }) { check(System.currentTimeMillis() < end) { "no \"$text\" in the app log" }; Thread.sleep(500) }
}

fun permissions() {
    val capture = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getLoopbackAddress(), CAPTURE), 8) }
    serveCapture(capture)
    adb("reverse", "tcp:$CAPTURE", "tcp:$CAPTURE")

    // Denied: the app is told, nothing is captured and no link opens.
    adb("shell", "am", "start", "-W", "-n", "$APP/.MainActivity", "--ei", "capturePort", "$CAPTURE")
    waitLog("consent requested")
    println("QA-35 deny: tapped \"${consent(listOf("Cancel"))}\"")
    waitLog("consent denied")
    check(captureLinks.poll(5, TimeUnit.SECONDS) == null) { "a link opened without consent" }
    check(captured.get() == 0)
    println("QA-35 deny: no capture, no link")
    adb("shell", "am", "force-stop", APP)

    // Granted: a foreground service of type mediaProjection, ScreenCapture with the real encoder, frames on the link.
    adb("shell", "am", "start", "-W", "-n", "$APP/.MainActivity", "--ei", "capturePort", "$CAPTURE")
    waitLog("consent requested")
    println("QA-35 grant: tapped \"${consent(listOf("Start now", "Start"))}\"")
    waitLog("capture started")
    val link = checkNotNull(captureLinks.poll(30, TimeUnit.SECONDS)) { "capture: no link" }
    val end = System.currentTimeMillis() + 30_000
    while (captured.get() < 30 || 7 !in nalTypes || 5 !in nalTypes) {
        check(System.currentTimeMillis() < end) { "capture: ${captured.get()} frames, NAL types $nalTypes" }
        Thread.sleep(50)
    }
    val fgs = adb("shell", "dumpsys", "activity", "services", APP)
    check("isForeground=true" in fgs) { "the capture service is not in the foreground" }
    println("QA-35 grant: ${captured.get()} encoded frames from the emulator's AVC encoder (NAL types ${nalTypes.sorted()}), foreground service running")

    // The app stopped: the projection and the link end; nothing reconnects.
    adb("shell", "am", "force-stop", APP)
    val closedAt = System.currentTimeMillis() + 10_000
    while (runCatching { link.getInputStream().read() }.getOrDefault(-1) >= 0) check(System.currentTimeMillis() < closedAt) { "capture link still open" }
    check(captureLinks.poll(5, TimeUnit.SECONDS) == null) { "capture reconnected after the app stopped" }
    println("QA-35 stop: the capture link closed and nothing reconnected")
    capture.close()
}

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
    permissions()
    println("QA-35 PASS (API $api): consent denied captures nothing; consent granted captures through a foreground service; stopping the app ends capture")
    println("QA-34 PASS (API $api): launch, frames, touches, link loss, background, foreground, rotation and force stop on a real Android runtime")
}
