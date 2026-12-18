import carlife.phone.protocol.*
import carlife.phone.sdk.Point
import carlife.phone.sdk.Touch
import carlife.phone.session.*
import carlife.phone.transport.TransportKind
import kotlin.random.Random

/*
 * QA-20 touch accuracy.
 *  A. Engine: touches from the head unit over the TOUCH channel, both modes (TOUCH_ACTION and the gesture messages),
 *     reach SessionListener.onTouch with the exact action, pointer index and coordinates, over the encoded sizes the
 *     display matrix (QA-14) produces.
 *  B. SDK geometry: the adapter builds Touch from the event as the SDK route does (video size, pointer ids 0 and 1)
 *     and Touch.fit maps it into the app's content (aspect fit, centered). An independent oracle in exact integer
 *     arithmetic decides, for every point, whether it lies in a bar (reject the whole gesture) and which content pixel
 *     it hits. 10,000+ seeded coordinates, in and out of bounds, over video sizes x content sizes.
 */

private val videoSizes = listOf( // what VIDEO_ENCODER_INIT_DONE answers across QA-14 (BAIDU, AS_REQUESTED, fixed)
    768 to 432, 1024 to 576, 1280 to 720, 1920 to 720, 1920 to 1080, 720 to 1280, 1024 to 1024, 1072 to 1920,
)
private val contentSizes = listOf( // the app's surface: phones landscape and portrait, tablets, odd sizes
    2400 to 1080, 1920 to 1080, 1600 to 720, 1280 to 720, 2560 to 1600, 1080 to 2400, 1024 to 1024, 801 to 479,
)

/** Exact oracle: null when the point lies outside the centered aspect-fit content, else the content pixel (floor). */
private fun oracle(w: Long, h: Long, cw: Long, ch: Long, x: Long, y: Long): Pair<Long, Long>? {
    // scale = min(w / cw, h / ch); compare w*ch with h*cw without division
    return if (w * ch <= h * cw) {
        // width-limited: scale = w / cw, left = 0, top = (h - ch*w/cw) / 2
        val xn = x * cw                       // x_c = x * cw / w
        val yn = 2 * y * cw - (h * cw - ch * w) // y_c = yn / (2 w)
        if (xn < 0 || yn < 0 || xn >= cw * w || yn >= ch * 2 * w) null
        else Math.floorDiv(xn, w) to Math.floorDiv(yn, 2 * w)
    } else {
        // height-limited: scale = h / ch, top = 0, left = (w - cw*h/ch) / 2
        val yn = y * ch
        val xn = 2 * x * ch - (w * ch - cw * h)
        if (xn < 0 || yn < 0 || xn >= cw * 2 * h || yn >= ch * h) null
        else Math.floorDiv(xn, 2 * h) to Math.floorDiv(yn, h)
    }
}

private class Sent(val type: Int, val action: Int, val x: Int, val y: Int, val px: Int, val py: Int)

private fun body(s: Sent): ByteArray = if (s.type == MsgType.TOUCH_ACTION)
    PbWriter().int32(1, s.action).int32(2, s.x).int32(3, s.y).int32(4, s.px).int32(5, s.py).toByteArray()
else PbWriter().int32(1, s.x).int32(2, s.y).int32(3, s.px).int32(4, s.py).toByteArray()

private val gestureActions = mapOf(
    MsgType.TOUCH_ACTION_BEGIN to 0, MsgType.TOUCH_ACTION_DOWN to 0, MsgType.TOUCH_ACTION_UP to 1,
    MsgType.TOUCH_ACTION_MOVE to 2, MsgType.TOUCH_SINGLE_CLICK to 3, MsgType.TOUCH_DOUBLE_CLICK to 3,
    MsgType.TOUCH_LONG_PRESS to 3, MsgType.TOUCH_ACTION_POINTER_DOWN to (5 or (1 shl 8)),
    MsgType.TOUCH_ACTION_POINTER_UP to 6, MsgType.TOUCH_ACTION_OTHERPOINTER_UP to (6 or (1 shl 8)),
)
private val rawActions = listOf(0, 1, 2, 3, 5 or (1 shl 8), 6 or (1 shl 8), 6)

/** A coordinate in [-margin, size + margin), biased to the edges where rounding and bars matter. */
private fun coord(r: Random, size: Int): Int = when (r.nextInt(10)) {
    0 -> r.nextInt(-40, 0)
    1 -> r.nextInt(size, size + 40)
    2 -> r.nextInt(0, 3)
    3 -> r.nextInt(size - 3, size)
    else -> r.nextInt(0, size)
}

fun main() {
    val random = Random(20261218)
    var events = 0
    var points = 0
    var accepted = 0
    var rejected = 0
    var pairs = 0
    for ((w, h) in videoSizes) {
        val t = FakeTransport(TransportKind.USB_AOA)
        val l = RecordingListener()
        val s = CarLifeSession(t, SessionConfig(DeviceInfo(), contentEncryption = false, startFallback = false), l)
        s.start()
        t.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0))
        l.await("connected 2.0")
        val sent = ArrayList<Sent>()
        repeat(160) {
            val gesture = random.nextInt(4) == 0
            val type = if (gesture) gestureActions.keys.random(random) else MsgType.TOUCH_ACTION
            val action = if (gesture) gestureActions.getValue(type) else rawActions.random(random)
            val two = random.nextInt(3) == 0
            // (0, 0) means "no second finger" on the wire, so a second finger is never exactly there
            var px = 0; var py = 0
            if (two) do { px = coord(random, w); py = coord(random, h) } while (px == 0 && py == 0)
            val e = Sent(type, action, coord(random, w), coord(random, h), px, py)
            sent += e
            t.receive(Channel.TOUCH, Wire.cmdInner(type, body(e)))
        }
        val deadline = System.nanoTime() + 5_000_000_000L
        while (synchronized(l.touches) { l.touches.size } < sent.size) { check(System.nanoTime() < deadline); Thread.sleep(2) }
        val got = synchronized(l.touches) { l.touches.toList() }
        check(got.size == sent.size)
        for ((e, ev) in sent.zip(got)) {
            // A. engine: exact pass-through, in order
            check(ev.action == e.action && ev.x == e.x && ev.y == e.y && ev.px == e.px && ev.py == e.py) { "engine changed a touch" }
            check(ev.gesture == (e.type != MsgType.TOUCH_ACTION))
            events++
            // B. SDK: Touch as the route builds it, then fit into each content size
            val pts = mutableListOf(Point(0, ev.x, ev.y))
            if (ev.fingers > 1) pts.add(Point(1, ev.px, ev.py))
            if (pts.size == 2) pairs++
            val touch = Touch(ev.action, w, h, pts, ev.gesture)
            for ((cw, ch) in contentSizes) {
                val fitted = touch.fit(cw, ch)
                val expect = pts.map { oracle(w.toLong(), h.toLong(), cw.toLong(), ch.toLong(), it.x.toLong(), it.y.toLong()) }
                points += pts.size
                if (expect.any { it == null }) {
                    check(fitted == null) { "${w}x$h -> ${cw}x$ch: $pts in a bar was not rejected (got ${fitted?.points})" }
                    rejected++
                } else {
                    checkNotNull(fitted) { "${w}x$h -> ${cw}x$ch: $pts inside the content was rejected" }
                    check(fitted.width == cw && fitted.height == ch && fitted.action == ev.action && fitted.gesture == ev.gesture)
                    for ((p, q) in pts.zip(fitted.points).zip(expect)) {
                        val (src, dst) = p
                        check(dst.id == src.id) { "pointer id" }
                        check(dst.x.toLong() == q!!.first && dst.y.toLong() == q.second) {
                            "${w}x$h -> ${cw}x$ch: (${src.x}, ${src.y}) mapped to (${dst.x}, ${dst.y}), oracle (${q.first}, ${q.second})"
                        }
                    }
                    accepted++
                }
            }
        }
        s.close()
    }
    println("QA-20 A engine: $events touches over ${videoSizes.size} encoded sizes (TOUCH_ACTION and 10 gesture messages, $pairs with a second finger) passed through exactly and in order")
    println("QA-20 B SDK geometry: $points coordinates in ${accepted + rejected} fits over ${videoSizes.size} video x ${contentSizes.size} content sizes: $accepted accepted at the oracle's pixel, $rejected rejected for a pointer in a bar or outside the video; pointer ids kept")
    check(events == 160 * videoSizes.size && points >= 10_000 && accepted > 0 && rejected > 0)
    println("QA-20 PASS: engine pass-through and SDK aspect-fit mapping agree with an exact integer oracle")
    println("QA-20 LIMITATION: the route's Touch construction is mirrored, not run (Android-only class); a second finger at exactly (0, 0) is indistinguishable from none on the CarLife wire; no physical touchscreen")
}
