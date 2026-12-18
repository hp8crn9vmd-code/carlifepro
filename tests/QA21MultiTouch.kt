import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.StreamTransport
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.random.Random

/*
 * QA-21 multi-touch and keys, through CarLifeSession and a loopback StreamTransport.
 *  A. Ordering: 3,000 seeded touches (TOUCH_ACTION and gesture messages) and hard keys interleaved on the TOUCH
 *     channel reach the listener in exactly the order sent, each with its exact content.
 *  B. Gestures: tap, drag, two-finger pinch, first finger lifting first, cancel, and the gesture-message forms (begin /
 *     move / up, clicks, pointer down / up). A MotionEvent pointer tracker (the app's view of the touches) must see
 *     only valid transitions and end every gesture with no pointer down.
 *  C. Interrupted gestures: a finger is down when the head unit pauses the video, when it disconnects, and when the
 *     phone closes the session. The app must not be left with a pointer down (a stuck press).
 *  D. Hard keys: every documented key code arrives as itself; rotary and Android mappings as documented.
 */

private sealed class In {
    data class T(val e: TouchEvent) : In()
    data class K(val code: Int) : In()
    object Pause : In()
    object Closed : In()
}

private class Listener : SessionListener {
    val seen = java.util.Collections.synchronizedList(ArrayList<In>())
    @Volatile var connected = false
    override fun onConnected(major: Int, minor: Int) { connected = true }
    override fun onTouch(event: TouchEvent) { seen += In.T(event) }
    override fun onHardKey(code: Int) { seen += In.K(code) }
    override fun onVideoPause() { seen += In.Pause }
    override fun onClosed(reason: String, byHeadUnit: Boolean) { seen += In.Closed }
}

private class Link : AutoCloseable {
    private val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1) }
    private val phone = Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)) }
    val hu: Socket = server.accept()
    val l = Listener()
    val s = CarLifeSession(StreamTransport.fromSocket(phone), SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false), l)

    init {
        s.start()
        send(Channel.CMD, MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        until { l.connected }
        send(Channel.CMD, MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        send(Channel.CMD, MsgType.VIDEO_ENCODER_START)
    }

    fun send(channel: Int, type: Int, body: ByteArray? = null) = synchronized(hu) {
        for (part in Wire.writeSequence(channel, Wire.cmdInner(type, body))) hu.getOutputStream().write(part)
        hu.getOutputStream().flush()
    }

    fun touch(type: Int, action: Int, x: Int, y: Int, px: Int = 0, py: Int = 0) = send(Channel.TOUCH, type,
        if (type == MsgType.TOUCH_ACTION) PbWriter().int32(1, action).int32(2, x).int32(3, y).int32(4, px).int32(5, py).toByteArray()
        else PbWriter().int32(1, x).int32(2, y).int32(3, px).int32(4, py).toByteArray())

    fun raw(action: Int, x: Int, y: Int, px: Int = 0, py: Int = 0) = touch(MsgType.TOUCH_ACTION, action, x, y, px, py)
    fun key(code: Int) = send(Channel.TOUCH, MsgType.TOUCH_CAR_HARD_KEY_CODE, PbWriter().int32(1, code).toByteArray())

    override fun close() {
        s.close()
        runCatching { hu.close() }
        runCatching { server.close() }
    }
}

private fun until(timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) { check(System.nanoTime() < end) { "timeout" }; Thread.sleep(2) }
}

/**
 * The app's view: Android MotionEvent semantics with at most two pointers (ids 0 and 1, as the SDK assigns them).
 * Raw TOUCH_ACTION 3 is CANCEL; in gesture messages 3 is a click (a complete tap). Throws on an invalid transition.
 */
private class Tracker {
    val down = sortedSetOf<Int>()
    fun apply(e: TouchEvent) {
        when (e.masked) {
            TouchEvent.ACTION_DOWN -> { check(down.isEmpty()) { "DOWN with pointers $down already down" }; down += 0 }
            TouchEvent.ACTION_POINTER_DOWN -> { check(down.size == 1) { "POINTER_DOWN with $down" }; down += if (0 in down) 1 else 0 }
            TouchEvent.ACTION_MOVE -> check(down.isNotEmpty()) { "MOVE with no pointer down" }
            TouchEvent.ACTION_POINTER_UP -> { check(down.size == 2) { "POINTER_UP with $down" }; down.remove(down.elementAt(e.pointerIndex)) }
            TouchEvent.ACTION_UP -> { check(down.size == 1) { "UP with $down" }; down.clear() }
            TouchEvent.ACTION_CANCEL_OR_CLICK -> if (e.gesture) check(down.isEmpty()) { "click during a press" } else down.clear()
            else -> error("unknown action ${e.action}")
        }
    }
}

private fun partA(): Int {
    val random = Random(21)
    Link().use { link ->
        val expected = ArrayList<In>()
        val gestures = listOf(MsgType.TOUCH_ACTION_DOWN to 0, MsgType.TOUCH_ACTION_UP to 1, MsgType.TOUCH_ACTION_MOVE to 2,
            MsgType.TOUCH_SINGLE_CLICK to 3, MsgType.TOUCH_ACTION_POINTER_DOWN to (5 or (1 shl 8)),
            MsgType.TOUCH_ACTION_OTHERPOINTER_UP to (6 or (1 shl 8)))
        repeat(3_000) {
            val x = random.nextInt(0, 1280)
            val y = random.nextInt(0, 720)
            val two = random.nextBoolean()
            val px = if (two) random.nextInt(1, 1280) else 0
            val py = if (two) random.nextInt(1, 720) else 0
            when (random.nextInt(3)) {
                0 -> { val a = listOf(0, 1, 2, 3, 5 or (1 shl 8), 6, 6 or (1 shl 8)).random(random); link.raw(a, x, y, px, py); expected += In.T(TouchEvent(a, x, y, px, py)) }
                1 -> { val (t, a) = gestures.random(random); link.touch(t, a, x, y, px, py); expected += In.T(TouchEvent(a, x, y, px, py, gesture = true)) }
                else -> { val k = random.nextInt(1, 0x32); link.key(k); expected += In.K(k) }
            }
        }
        until { link.l.seen.size >= expected.size }
        val got = synchronized(link.l.seen) { link.l.seen.toList() }
        check(got == expected) { "order or content differs at ${got.zip(expected).indexOfFirst { it.first != it.second }}" }
        println("QA-21 A ordering: 3000 interleaved touches (raw and gesture) and hard keys arrived exactly and in order")
    }
    return 1
}

private fun partB(): Int {
    var n = 0
    Link().use { link ->
        val scripts: List<Pair<String, List<() -> Unit>>> = listOf(
            "tap" to listOf({ link.raw(0, 100, 100) }, { link.raw(1, 100, 100) }),
            "drag" to listOf({ link.raw(0, 10, 10) }) + (1..20).map { i -> { link.raw(2, 10 + i * 30, 10 + i * 15) } } + listOf({ link.raw(1, 610, 310) }),
            "pinch" to listOf({ link.raw(0, 600, 300) }, { link.raw(5 or (1 shl 8), 600, 300, 700, 400) }) +
                (1..10).map { i -> { link.raw(2, 600 - i * 10, 300 - i * 5, 700 + i * 10, 400 + i * 5) } } +
                listOf({ link.raw(6 or (1 shl 8), 500, 250, 800, 450) }, { link.raw(1, 500, 250) }),
            "first finger lifts first" to listOf({ link.raw(0, 100, 100) }, { link.raw(5 or (1 shl 8), 100, 100, 300, 300) },
                { link.raw(6, 100, 100, 300, 300) }, { link.raw(2, 310, 310) }, { link.raw(1, 310, 310) }),
            "cancel" to listOf({ link.raw(0, 50, 50) }, { link.raw(2, 60, 60) }, { link.raw(3, 60, 60) }),
            "gesture begin/move/up" to listOf({ link.touch(MsgType.TOUCH_ACTION_BEGIN, 0, 5, 5) }, { link.touch(MsgType.TOUCH_ACTION_MOVE, 0, 50, 5) },
                { link.touch(MsgType.TOUCH_ACTION_UP, 0, 90, 5) }),
            "gesture clicks" to listOf({ link.touch(MsgType.TOUCH_SINGLE_CLICK, 0, 5, 5) }, { link.touch(MsgType.TOUCH_DOUBLE_CLICK, 0, 5, 5) },
                { link.touch(MsgType.TOUCH_LONG_PRESS, 0, 5, 5) }),
            "gesture two fingers" to listOf({ link.touch(MsgType.TOUCH_ACTION_DOWN, 0, 100, 100) },
                { link.touch(MsgType.TOUCH_ACTION_POINTER_DOWN, 0, 100, 100, 200, 200) }, { link.touch(MsgType.TOUCH_ACTION_MOVE, 0, 90, 90, 210, 210) },
                { link.touch(MsgType.TOUCH_ACTION_OTHERPOINTER_UP, 0, 90, 90, 210, 210) }, { link.touch(MsgType.TOUCH_ACTION_UP, 0, 90, 90) }),
            "gesture first finger up" to listOf({ link.touch(MsgType.TOUCH_ACTION_DOWN, 0, 100, 100) },
                { link.touch(MsgType.TOUCH_ACTION_POINTER_DOWN, 0, 100, 100, 200, 200) },
                { link.touch(MsgType.TOUCH_ACTION_POINTER_UP, 0, 100, 100, 200, 200) }, { link.touch(MsgType.TOUCH_ACTION_UP, 0, 200, 200) }),
        )
        for ((name, steps) in scripts) {
            val before = link.l.seen.size
            steps.forEach { it() }
            until { link.l.seen.size >= before + steps.size }
            val events = synchronized(link.l.seen) { link.l.seen.subList(before, link.l.seen.size).toList() }
            check(events.size == steps.size && events.all { it is In.T })
            val tracker = Tracker()
            for (e in events) tracker.apply((e as In.T).e)
            check(tracker.down.isEmpty()) { "$name: pointers ${tracker.down} still down" }
            n++
        }
        println("QA-21 B gestures: ${scripts.joinToString { it.first }}: valid transitions, no pointer left down")
    }
    return n
}

/** A finger is down; [interrupt] happens; returns the pointers the app still holds afterwards and what it saw. */
private fun interrupted(interrupt: (Link) -> Unit, done: (Listener) -> Boolean): Pair<Set<Int>, List<In>> {
    Link().use { link ->
        link.raw(0, 400, 300)
        link.raw(5 or (1 shl 8), 400, 300, 500, 350)
        link.raw(2, 410, 305, 510, 355)
        until { link.l.seen.size >= 3 }
        interrupt(link)
        until { done(link.l) }
        Thread.sleep(100)
        val seen = synchronized(link.l.seen) { link.l.seen.toList() }
        val tracker = Tracker()
        for (e in seen) if (e is In.T) tracker.apply(e.e)
        return tracker.down.toSet() to seen
    }
}

private fun partC(): Int {
    val cases = listOf<Triple<String, (Link) -> Unit, (Listener) -> Boolean>>(
        Triple("head unit pauses the video", { it.send(Channel.CMD, MsgType.VIDEO_ENCODER_PAUSE) }, { l -> In.Pause in l.seen }),
        Triple("head unit disconnects", { it.hu.close() }, { l -> In.Closed in l.seen }),
        Triple("phone closes the session", { it.s.close() }, { l -> In.Closed in l.seen }),
    )
    val failures = ArrayList<String>()
    for ((name, interrupt, done) in cases) {
        val (stuck, seen) = interrupted(interrupt, done)
        val tail = seen.drop(3).map { if (it is In.T) "touch ${it.e.masked}" else it.javaClass.simpleName }
        println("QA-21 C $name with two fingers down: after it the app saw $tail; pointers still down: ${stuck.ifEmpty { "none" }}")
        if (stuck.isNotEmpty()) failures += name
    }
    check(failures.isEmpty()) { "stuck pointers after: $failures" }
    return cases.size
}

private fun partD(): Int {
    Link().use { link ->
        val codes = (0x01..0x31).toList()
        val before = link.l.seen.size
        codes.forEach { link.key(it) }
        until { link.l.seen.size >= before + codes.size }
        check(link.l.seen.subList(before, link.l.seen.size).toList() == codes.map { In.K(it) })
    }
    check(HardKey.rotaryDelta(HardKey.SELECTOR_NEXT) == 1 && HardKey.rotaryDelta(HardKey.SELECTOR_PREVIOUS) == -1 && HardKey.rotaryDelta(HardKey.OK) == null)
    // Independent table of the documented Android equivalents (KeyEvent constants).
    val android = mapOf(HardKey.SEEK_ADD to 87, HardKey.SEEK_SUB to 88, HardKey.MEDIA_START to 126, HardKey.MEDIA_STOP to 127,
        HardKey.PHONE_CALL to 5, HardKey.PHONE_END to 6, HardKey.BACK to 4, HardKey.OK to 23, HardKey.MOVE_LEFT to 21,
        HardKey.MOVE_RIGHT to 22, HardKey.MOVE_UP to 19, HardKey.MOVE_DOWN to 20, HardKey.VR_START to 84, HardKey.MAIN to 3,
        HardKey.MEDIA to 209, HardKey.STAR to 17, HardKey.POUND to 18, HardKey.DEL to 67) +
        (0..9).associate { HardKey.NUMBER_0 + it to 7 + it }
    for (c in 0x01..0x31) check(HardKey.toAndroidKeyCode(c) == android[c]) { "Android key for $c" }
    println("QA-21 D hard keys: 49 codes (0x01-0x31) delivered as themselves and in order; rotary +1/-1; Android equivalents match the documented table (volume, HOME and sources left to the head unit)")
    return 1
}

fun main() {
    println("QA-21 criteria: exact order and content of touches and keys; valid MotionEvent transitions with no pointer left down after each gesture; no pointer left down after a pause, a disconnect or a close mid-gesture")
    val a = partA()
    val b = partB()
    val d = partD()
    val c = partC()
    check(a == 1 && b == 9 && c == 3 && d == 1)
    println("QA-21 PASS: ordering, 9 gestures, 3 interruptions, hard keys")
    println("QA-21 LIMITATION: loopback stream transport; the app's pointer view is modelled (MotionEvent semantics), not an Android view; Baidu's protocol carries at most two fingers")
}
