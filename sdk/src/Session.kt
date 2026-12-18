package carlife.phone.sdk

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

enum class Mode { USB_ONLY, USB_DEBUGGING, WIRELESS_DEBUGGING, WIRELESS }
enum class Phase { IDLE, CONNECTING, NEGOTIATING, CONNECTED, PLAYING, PAUSED, RETRYING, CLOSED }
enum class Reason { CANCELLED, LOST, TIMEOUT, DENIED, REJECTED, PAIR_AGAIN, APPROVAL_REQUIRED, INVALID, DISCONNECTED, ERROR }
enum class Audio { NONE, PCM16_LE, AAC_ADTS }
enum class Avc { BASELINE, CONSTRAINED_BASELINE, CONSTRAINED_HIGH }

data class Format(val width: Int, val height: Int, val fps: Int, val bitrate: Int,
                  val avc: Avc, val audio: Audio, val sampleRate: Int)
data class Point(val id: Int, val x: Int, val y: Int)
data class Touch(val action: Int, val width: Int, val height: Int, val points: List<Point>,
                 val gesture: Boolean = false) {
    /** Aspect-fit, centered content. Reject the entire gesture if any pointer is in a bar. */
    fun fit(contentWidth: Int, contentHeight: Int): Touch? {
        if (minOf(width, height, contentWidth, contentHeight) <= 0 || points.isEmpty()) return null
        // Exact integer arithmetic: with doubles, points that land exactly on a content pixel boundary came out one
        // pixel short, and the first row or column of a letterboxed picture could be rejected (QA-20).
        val w = width.toLong()
        val h = height.toLong()
        val cw = contentWidth.toLong()
        val ch = contentHeight.toLong()
        val widthLimited = w * ch <= h * cw // scale = min(w / cw, h / ch)
        return copy(width = contentWidth, height = contentHeight, points = points.map {
            // content coordinate = numerator / denominator
            val xn: Long
            val xd: Long
            val yn: Long
            val yd: Long
            if (widthLimited) { // full width, bars above and below
                xn = it.x * cw; xd = w
                yn = 2 * it.y * cw - (h * cw - ch * w); yd = 2 * w
            } else { // full height, bars left and right
                xn = 2 * it.x * ch - (w * ch - cw * h); xd = 2 * h
                yn = it.y * ch; yd = h
            }
            if (xn < 0 || yn < 0 || xn >= cw * xd || yn >= ch * yd) return null
            Point(it.id, (xn / xd).toInt(), (yn / yd).toInt())
        })
    }
}

data class Event(val phase: Phase, val attempt: Int, val elapsedMs: Long, val reason: Reason? = null)
data class Diagnostics(val mode: Mode, val events: List<Event>, val videoFrames: Long,
                       val audioPackets: Long, val dropped: Long, val callbackErrors: Long)

interface Listener {
    fun onEvent(event: Event) {}
    fun onStream(output: Output) {}
    fun onKeyFrameRequest() {}
    fun onTouch(touch: Touch) {}
    /** Protocol key code. A null action is an instantaneous key. */
    fun onKey(code: Int, action: Int?, modifiers: Int) {}
}

class Endpoint internal constructor(val mode: Mode, internal val connect: (Attempt) -> Reason)

internal class Counters {
    val video = AtomicLong()
    val audio = AtomicLong()
    val dropped = AtomicLong()
    val errors = AtomicLong()
}

/** Valid for this format and connection only. Supply codec config before the first IDR. */
class Output internal constructor(
    val format: Format,
    private val owner: Attempt,
    private val config: (ByteArray) -> Unit,
    private val sendVideo: (ByteArray, Long, Boolean) -> Boolean,
    private val sendAudio: (ByteArray, Long) -> Boolean
) {
    val active get() = owner.active && owner.output === this

    /**
     * Bitrate the encoder should run at now, in bit/s. Starts at [Format.bitrate] and follows the link while this
     * output stays valid (bandwidth-adaptive bitrate). Apply a change without restarting the encoder, for example with
     * `MediaCodec.setParameters` and `PARAMETER_KEY_VIDEO_BITRATE`.
     */
    @Volatile var targetBitrate: Int = format.bitrate
        internal set
    fun configure(annexB: ByteArray): Boolean {
        require(annexB.isNotEmpty())
        if (!active) return false
        config(annexB.copyOf())
        return true
    }
    fun video(annexB: ByteArray, ptsUs: Long, keyFrame: Boolean): Boolean {
        require(ptsUs >= 0 && annexB.isNotEmpty())
        return submit(owner.counts.video) { sendVideo(annexB, ptsUs, keyFrame) }
    }
    fun audio(packet: ByteArray, ptsUs: Long): Boolean {
        require(ptsUs >= 0 && packet.isNotEmpty())
        if (format.audio == Audio.PCM16_LE) require(packet.size % 4 == 0)
        return submit(owner.counts.audio) { format.audio != Audio.NONE && sendAudio(packet, ptsUs) }
    }
    private inline fun submit(counter: AtomicLong, block: () -> Boolean): Boolean {
        val sent = try { active && block() }
        catch (e: IllegalStateException) { if (active) throw e else false }
        catch (_: IOException) { owner.failLink(); false }
        (if (sent) counter else owner.counts.dropped).incrementAndGet()
        return sent
    }
}

internal class Attempt(val counts: Counters, private val listener: Listener,
                       private val emit: (Phase) -> Unit) : AutoCloseable {
    private val cleanup = ArrayDeque<() -> Unit>()
    private val drained = CountDownLatch(1)
    fun awaitCleanup() = drained.await()
    private val closed = AtomicBoolean()
    @Volatile var output: Output? = null
        private set
    @Volatile var lost = false
        private set
    @Volatile var played = false
        private set
    val active get() = !closed.get()

    fun failLink() { lost = true; close() }
    fun own(release: () -> Unit) {
        synchronized(cleanup) {
            if (active) { cleanup.addFirst(release); return }
        }
        release()
        throw InterruptedException()
    }
    fun signal(block: Listener.() -> Unit) {
        if (active) try { listener.block() } catch (_: Exception) { counts.errors.incrementAndGet() }
    }
    fun phase(value: Phase) { if (active) emit(value) }
    fun pause() { output = null; phase(Phase.PAUSED) }
    fun publish(value: Output) {
        output = value
        if (active) played = true
        phase(Phase.PLAYING)
        signal { onStream(value) }
    }
    fun tunnel(port: Int): Socket {
        val socket = Socket()
        own { socket.close() }
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress("127.0.0.1", port), 5000)
        return socket
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        output = null
        val releases = synchronized(cleanup) { cleanup.toList().also { cleanup.clear() } }
        try {
            for (release in releases) runCatching { release() }
        } finally { drained.countDown() }
    }
}

/** Single-use session. Callbacks run on worker threads and must return promptly. */
class ProjectionSession(
    private val endpoint: Endpoint,
    private val listener: Listener,
    private val retries: Int = 2
) : AutoCloseable {
    private val started = AtomicBoolean()
    private val cancelled = CountDownLatch(1)
    @Volatile private var cancellation = Reason.CANCELLED
    internal fun captureFailed() { cancellation = Reason.ERROR; close() }
    private val done = CountDownLatch(1)
    private val counts = Counters()
    private val history = ArrayDeque<Event>()
    private var origin = 0L
    @Volatile private var attempt = 0
    @Volatile private var current: Attempt? = null
    @Volatile var state = Event(Phase.IDLE, 0, 0)
        private set

    init { require(retries in 0..8) }

    fun start(): ProjectionSession {
        check(started.compareAndSet(false, true))
        origin = System.nanoTime()
        thread(name = "carlifepro-sdk", isDaemon = true) {
            var result = Reason.ERROR
            try {
                // Failed attempts in a row. An attempt that played earns a fresh budget and backoff: the retry
                // limit bounds one outage, not the number of outages over a long drive.
                var index = 0
                while (true) {
                    if (cancelled.count == 0L) break
                    val number = attempt + 1
                    attempt = number
                    val run = Attempt(counts, listener) { record(it, expected = number) }
                    current = run
                    result = try {
                        if (cancelled.count == 0L) break
                        run.phase(Phase.CONNECTING)
                        if (!run.active) break
                        endpoint.connect(run)
                    } catch (_: SecurityException) { Reason.DENIED }
                    catch (_: SocketTimeoutException) { Reason.TIMEOUT }
                    catch (_: IOException) { Reason.LOST }
                    catch (_: InterruptedException) { Reason.CANCELLED }
                    catch (_: IllegalArgumentException) { Reason.INVALID }
                    catch (_: Exception) { Reason.ERROR }
                    finally { run.close(); run.awaitCleanup(); current = null }
                    if (run.lost && result == Reason.CANCELLED) result = Reason.LOST
                    if (run.played) index = 0
                    if (index == retries || cancelled.count == 0L ||
                        (result != Reason.LOST && result != Reason.TIMEOUT)) break
                    record(Phase.RETRYING, result)
                    if (cancelled.await(minOf(8000L, 250L shl index), TimeUnit.MILLISECONDS)) break
                    index++
                }
            } finally {
                try { record(Phase.CLOSED, if (cancelled.count == 0L) cancellation else result) }
                finally { done.countDown() }
            }
        }
        return this
    }

    private fun record(phase: Phase, reason: Reason? = null, expected: Int = attempt) {
        val event = synchronized(history) {
            if (state.phase == Phase.CLOSED || expected != attempt) return
            val event = Event(phase, attempt, (System.nanoTime() - origin) / 1_000_000, reason)
            state = event
            if (history.size == 64) history.removeFirst()
            history.addLast(event)
            event
        }
        try { listener.onEvent(event) } catch (_: Exception) { counts.errors.incrementAndGet() }
    }

    fun diagnostics() = Diagnostics(endpoint.mode, synchronized(history) { history.toList() },
        counts.video.get(), counts.audio.get(), counts.dropped.get(), counts.errors.get())

    fun awaitClosed(timeoutMs: Long) = done.await(timeoutMs, TimeUnit.MILLISECONDS)
    override fun close() {
        cancelled.countDown()
        current?.close()
        if (started.compareAndSet(false, true)) {
            origin = System.nanoTime()
            try { record(Phase.CLOSED, Reason.CANCELLED) } finally { done.countDown() }
        }
    }
}
