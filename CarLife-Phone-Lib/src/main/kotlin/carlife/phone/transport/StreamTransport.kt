package carlife.phone.transport

import carlife.phone.CarLifeLogger
import carlife.phone.protocol.Channel
import carlife.phone.protocol.FrameParser
import carlife.phone.protocol.InnerAssembler
import carlife.phone.protocol.Wire
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One byte stream with outer headers `[channel u32][length u32]`: USB AOA or a TCP stream.
 *
 * One FIFO queue for all channels and a single writer thread: the outer header goes as its own write and the inner
 * message follows in pieces of at most 16 KiB ([Wire.writeSequence]), or as one write in whole-write mode
 * ([Wire.writeWhole], Mobis CCNC). The reader feeds [FrameParser] (with resync) and [InnerAssembler].
 *
 * On Android, open the accessory with `UsbManager.openAccessory(accessory)` and pass
 * `FileInputStream(pfd.fileDescriptor)`, `FileOutputStream(pfd.fileDescriptor)` and `closeAction = { pfd.close() }`.
 */
class StreamTransport(
    private val input: InputStream,
    private val output: OutputStream,
    override val kind: TransportKind = TransportKind.USB_AOA,
    override val label: String = kind.label,
    /** Closes the underlying descriptor or socket; called first in [close] to unblock a pending read. */
    private val closeAction: () -> Unit = {},
    private val log: CarLifeLogger = CarLifeLogger.NONE,
    private val clock: () -> Long = ::monotonicMs,
) : Transport {

    private class Packet(val channel: Int, val inner: ByteArray)

    private val queue = LinkedBlockingQueue<Packet>()
    private val videoBytes = AtomicLong()
    private val videoFrames = AtomicInteger()
    @Volatile private var videoWriteStartedMs = -1L
    private val drain = DrainMeter()
    private val assembler = InnerAssembler()
    @Volatile private var desyncs = 0
    @Volatile private var resyncs = 0
    private var desyncAtMs = 0L
    private val parser = FrameParser(onDesync = {
        desyncs++
        desyncAtMs = clock()
        log.error("stream desync: invalid outer header, searching for the next header (#$desyncs)")
    }) { skipped ->
        assembler.reset()
        resyncs++
        log.info("stream resync: header found after ${clock() - desyncAtMs} ms, skipped $skipped bytes (#$resyncs)")
    }
    private val closed = AtomicBoolean(false)
    private var reader: Thread? = null
    private var writer: Thread? = null
    @Volatile private var wholeWrites = false
    @Volatile private var rx = 0L

    override val framingLost: Int get() = desyncs
    override val framingRecovered: Int get() = resyncs
    override val rxBytes: Long get() = rx
    override val queuedVideoBytes: Long get() = videoBytes.get()
    override val queuedVideoFrames: Int get() = videoFrames.get()
    override val videoWriteAgeMs: Long
        get() = videoWriteStartedMs.let { if (it < 0) 0L else (clock() - it).coerceAtLeast(0) }
    override val drainBytesPerSec: Double get() = drain.bytesPerSec

    override fun setWholeWrites(on: Boolean) {
        wholeWrites = on
    }

    override fun queueSize(channel: Int): Int = queue.size

    override fun dropQueued(channel: Int, predicate: (ByteArray) -> Boolean): Int {
        var n = 0
        queue.removeIf { p ->
            val drop = p.channel == channel && p.channel != Channel.VIDEO && predicate(p.inner)
            if (drop) n++
            drop
        }
        return n
    }

    override fun start(
        sink: (channel: Int, inner: ByteArray) -> Unit,
        onWritten: (channel: Int, inner: ByteArray) -> Unit,
        onClosed: (reason: String) -> Unit,
    ) {
        writer = Thread({ writeLoop(onWritten, onClosed) }, "carlife-writer").also { it.isDaemon = true; it.start() }
        reader = Thread({ readLoop(sink, onClosed) }, "carlife-reader").also { it.isDaemon = true; it.start() }
    }

    override fun send(channel: Int, inner: ByteArray) {
        if (closed.get()) return
        if (channel == Channel.VIDEO) {
            videoBytes.addAndGet(inner.size.toLong())
            videoFrames.incrementAndGet()
        }
        queue.add(Packet(channel, inner))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        quietly { closeAction() }
        writer?.interrupt()
        reader?.interrupt()
        quietly { input.close() }
        quietly { output.close() }
    }

    private fun readLoop(sink: (Int, ByteArray) -> Unit, onClosed: (String) -> Unit) {
        val buf = ByteArray(Wire.CHUNK)
        try {
            while (!closed.get()) {
                val n = input.read(buf)
                if (n < 0) {
                    if (closed.compareAndSet(false, true)) shutdown("read EOF (head unit disconnected)", onClosed)
                    return
                }
                rx += n
                parser.feed(buf, 0, n) { channel, inner -> assembler.feed(channel, inner, sink) }
            }
        } catch (e: Exception) {
            if (closed.compareAndSet(false, true)) {
                log.error("read failed", e)
                shutdown("read error: ${e.message}", onClosed)
            }
        }
    }

    private fun writeLoop(onWritten: (Int, ByteArray) -> Unit, onClosed: (String) -> Unit) {
        try {
            while (!closed.get()) {
                val p = queue.take()
                val video = p.channel == Channel.VIDEO
                if (video) videoWriteStartedMs = clock()
                val t0 = System.nanoTime()
                try {
                    writeFramed(p.channel, p.inner)
                } finally {
                    if (video) {
                        videoWriteStartedMs = -1L
                        videoBytes.addAndGet(-p.inner.size.toLong())
                        videoFrames.decrementAndGet()
                    }
                }
                drain.onWrite(clock(), video, p.inner.size, System.nanoTime() - t0)
                onWritten(p.channel, p.inner)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (closed.compareAndSet(false, true)) {
                log.error("write failed", e)
                shutdown("write error: ${e.message}", onClosed)
            }
        }
    }

    /**
     * Writes one message exactly as [Wire.writeSequence] / [Wire.writeWhole] describe it (same write boundaries), but
     * straight from [inner] without copying it into per-chunk arrays.
     */
    private fun writeFramed(channel: Int, inner: ByteArray) {
        output.write(Wire.outerHeader(channel, inner.size))
        if (wholeWrites) {
            if (inner.isNotEmpty()) output.write(inner)
        } else {
            var off = 0
            while (off < inner.size) {
                val n = minOf(Wire.CHUNK, inner.size - off)
                output.write(inner, off, n)
                off += n
            }
        }
        output.flush()
    }

    /** The link failed: release the descriptor and the other thread, then report once. */
    private fun shutdown(reason: String, onClosed: (String) -> Unit) {
        quietly { closeAction() }
        val me = Thread.currentThread()
        if (writer !== me) writer?.interrupt()
        if (reader !== me) reader?.interrupt()
        quietly { input.close() }
        quietly { output.close() }
        onClosed(reason)
    }

    companion object {
        /** A TCP stream with outer headers, for example to a head unit emulator on a PC (`adb reverse`). */
        fun fromSocket(socket: Socket, log: CarLifeLogger = CarLifeLogger.NONE): StreamTransport {
            socket.tcpNoDelay = true
            return StreamTransport(
                socket.getInputStream(), socket.getOutputStream(), TransportKind.TCP_STREAM,
                "tcp ${socket.inetAddress?.hostAddress}:${socket.port}", { socket.close() }, log,
            )
        }

        internal inline fun quietly(f: () -> Unit) {
            try {
                f()
            } catch (_: IOException) {
            } catch (_: RuntimeException) {
            }
        }
    }
}
