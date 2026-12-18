package carlife.phone.transport

import carlife.phone.CarLifeLogger
import carlife.phone.protocol.Channel
import carlife.phone.protocol.InnerAssembler
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.Wire
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Ports of wireless CarLife (Baidu phone app 8.6.7, `CommonParams`). The head unit connects to the phone as a TCP client. */
object Tcp6Ports {
    val DEFAULT: Map<Int, Int> = linkedMapOf(
        Channel.CMD to 7240, Channel.VIDEO to 8240, Channel.MEDIA to 9240,
        Channel.TTS to 9241, Channel.VR to 9242, Channel.TOUCH to 9340,
    )

    /** Baidu's "data" channel: accepted and drained, not part of the six. */
    const val DATA = 9440
}

class BadInnerHeader(message: String) : IOException(message)

/**
 * Inner messages from the socket of one channel, without outer header: an 8-byte header (CMD, TOUCH: u16 length) or a
 * 12-byte header (VIDEO, MEDIA, TTS, VR: u32 length), then the body by the declared length (as Baidu's
 * `ConnectSocket.readData`). An invalid header closes the link with a reason.
 */
object InnerCodec {
    /** The next whole inner message; null = clean EOF at a message boundary; EOFException = cut mid-message. */
    fun read(channel: Int, din: DataInputStream): ByteArray? {
        val hl = Channel.innerHeaderSize(channel)
        val hdr = ByteArray(hl)
        val first = din.read()
        if (first < 0) return null
        hdr[0] = first.toByte()
        din.readFully(hdr, 1, hl - 1)
        val cmd = Channel.isCmdStyle(channel)
        val declared = if (cmd) Wire.u16(hdr, 0) else Wire.u32(hdr, 0)
        val type = Wire.u32(hdr, if (cmd) 4 else 8)
        val limit = if (cmd) InnerAssembler.MAX_CMD_DECLARED else InnerAssembler.MAX_STREAM_DECLARED
        if (declared !in 0..limit) throw BadInnerHeader("invalid length on channel ${Channel.name(channel)} (limit $limit)")
        // VW CNS3 (Tiguan L Pro) sends VIDEO_HEARTBEAT into the CMD socket in an 8-byte CMD frame with length 0.
        val cmdHeartbeat = channel == Channel.CMD && type == MsgType.VIDEO_HEARTBEAT && declared == 0
        if (!cmdHeartbeat && type ushr 16 != channel) {
            throw BadInnerHeader("message type does not match channel ${Channel.name(channel)}")
        }
        val inner = ByteArray(hl + declared)
        System.arraycopy(hdr, 0, inner, 0, hl)
        din.readFully(inner, hl, declared)
        if (cmdHeartbeat) skipHeartbeatTail(din)
        return inner
    }

    /**
     * A heartbeat in the CMD socket may also come with a 12-byte video header: then 4 bytes of it are still unread
     * after the 8 already taken. Look ahead only when 12 bytes are buffered (never block): when the next CMD header
     * starts 4 bytes later rather than right away, skip the tail.
     */
    private fun skipHeartbeatTail(din: DataInputStream) {
        if (!din.markSupported() || din.available() < 12) return
        val p = ByteArray(12)
        din.mark(12)
        din.readFully(p)
        din.reset()
        fun cmdType(t: Int) = t ushr 16 == Channel.CMD || t == MsgType.VIDEO_HEARTBEAT
        if (!cmdType(Wire.u32(p, 4)) && cmdType(Wire.u32(p, 8))) din.skipBytes(4)
    }

    /** All inner messages of a stream (tests and diagnostics). */
    fun readAll(channel: Int, input: InputStream): List<ByteArray> {
        val din = DataInputStream(input)
        val out = ArrayList<ByteArray>()
        while (true) out += read(channel, din) ?: return out
    }
}

class LinkSetupException(message: String) : Exception(message)

/**
 * Server side of wireless CarLife: listens on the six channel ports (+ data port 9440) of one address and waits for
 * the head unit.
 *
 * Rules: the first connection on a port wins and a second one is closed (Baidu lets the last one win); all sockets
 * must come from the address of the first accepted one; after the first socket the other five must arrive within
 * [assemblyTimeoutMs], otherwise the partial set is dropped and the wait starts over. The listeners stay open until
 * the transport closes, to reject stray connections.
 *
 * Discovery: the head unit learns the phone's address from [HotspotBeacon] (phone hotspot) or from its own Wi-Fi
 * Direct / access point setup.
 */
class Tcp6Listener(
    private val bind: InetAddress,
    private val ports: Map<Int, Int> = Tcp6Ports.DEFAULT,
    private val dataPort: Int? = Tcp6Ports.DATA,
    private val log: CarLifeLogger = CarLifeLogger.NONE,
    private val clock: () -> Long = ::monotonicMs,
    /** Which peers to accept when bound to 0.0.0.0, for example only the beacon's subnets. */
    private val peerOk: (InetAddress) -> Boolean = { true },
    private val assemblyTimeoutMs: Long = 15_000L,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val servers = LinkedHashMap<Int, ServerSocket>()
    private val accepted = LinkedHashMap<Int, Socket>()
    private var dataSocket: Socket? = null
    private var peer: InetAddress? = null
    private var closed = false
    private var handedOff = false
    private var assemblyStartedMs: Long? = null

    init {
        require(assemblyTimeoutMs > 0)
    }

    /** Opens all ports. If any of the six fails, everything is closed and the exception says which. */
    fun open(): Tcp6Listener {
        val all = LinkedHashMap(ports)
        if (dataPort != null) all[DATA_CHAN] = dataPort
        try {
            for ((chan, port) in all) {
                val s = ServerSocket()
                s.reuseAddress = true
                try {
                    s.bind(InetSocketAddress(bind, port), 4)
                } catch (e: IOException) {
                    s.close()
                    if (chan == DATA_CHAN) {
                        log.info("tcp6: data port $port not available (${e.message}), continuing without it")
                        continue
                    }
                    throw LinkSetupException("tcp6: port ${chanName(chan)} $port failed: ${e.message}")
                }
                lock.withLock { servers[chan] = s }
            }
        } catch (e: Exception) {
            close()
            throw e
        }
        for ((chan, s) in lock.withLock { servers.toMap() }) {
            Thread({ acceptLoop(chan, s) }, "tcp6-accept-${chanName(chan)}").apply { isDaemon = true }.start()
        }
        log.info("tcp6: listening on ${bind.hostAddress} ports ${ports.values.joinToString(",")}")
        return this
    }

    /** Address of the first accepted peer (the head unit after 6/6); null before the first connection. */
    val peerAddress: InetAddress? get() = lock.withLock { peer }

    /** Actual port of a channel (tests bind port 0). */
    fun boundPort(channel: Int): Int = lock.withLock { servers[channel]?.localPort ?: -1 }

    /** Waits for all six sockets. On timeout everything is closed and the exception lists the missing channels. */
    fun await(timeoutMs: Long, label: String = "wifi"): WifiTransport {
        val start = clock()
        lock.withLock {
            check(!handedOff) { "tcp6: transport already handed off" }
            while (!closed && accepted.size < ports.size) {
                expireAssemblyLocked()
                val now = clock()
                val left = timeoutMs - (now - start)
                if (left <= 0) break
                val assemblyLeft = assemblyStartedMs?.let { assemblyTimeoutMs - (now - it) }
                changed.await(minOf(left, assemblyLeft ?: left, 250L).coerceAtLeast(1), TimeUnit.MILLISECONDS)
            }
            if (closed) throw LinkSetupException("tcp6: listener closed before 6/6 (${accepted.size}/${ports.size})")
            if (accepted.size < ports.size) {
                val missing = ports.filterKeys { it !in accepted }.map { (c, p) -> "${Channel.name(c)}($p)" }
                val k = accepted.size
                dropAccepted()
                closeLocked()
                throw LinkSetupException("tcp6: $k/${ports.size} connected within ${timeoutMs / 1000} s, missing ${missing.joinToString(", ")}")
            }
            handedOff = true
            log.info("tcp6: ${ports.size}/${ports.size} sockets from ${peer?.hostAddress}")
            return WifiTransport(LinkedHashMap(accepted), ports, "$label, head unit ${peer?.hostAddress}", { close() }, log, clock)
        }
    }

    fun close() {
        lock.withLock { closeLocked() }
    }

    /** Cancels setup before 6/6: closes everything, accepted sockets included. */
    fun abort() {
        lock.withLock {
            dropAccepted()
            closeLocked()
        }
    }

    private fun closeLocked() {
        if (closed) return
        closed = true
        for (s in servers.values) quiet { s.close() }
        // Once handed off, channel sockets belong to the transport; before that this listener owns them.
        if (!handedOff) dropAccepted()
        dataSocket?.let { quiet { it.close() } }
        changed.signalAll()
    }

    private fun dropAccepted() {
        for (s in accepted.values) quiet { s.close() }
    }

    private fun expireAssemblyLocked() {
        val started = assemblyStartedMs ?: return
        if (closed || handedOff || accepted.size == ports.size || clock() - started < assemblyTimeoutMs) return
        log.info("tcp6: only ${accepted.size}/${ports.size} sockets within ${assemblyTimeoutMs} ms, starting over")
        dropAccepted()
        accepted.clear()
        dataSocket?.let { quiet { it.close() } }
        dataSocket = null
        peer = null
        assemblyStartedMs = null
        changed.signalAll()
    }

    private fun acceptLoop(chan: Int, server: ServerSocket) {
        while (true) {
            val s = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            onAccept(chan, s)
        }
    }

    private fun onAccept(chan: Int, s: Socket) {
        val addr = s.inetAddress
        lock.withLock {
            expireAssemblyLocked()
            val reject = when {
                closed -> "closed"
                chan == DATA_CHAN && dataSocket != null -> "duplicate"
                chan != DATA_CHAN && accepted.containsKey(chan) -> "duplicate"
                peer != null && addr != peer -> "other peer"
                peer == null && !peerOk(addr) -> "peer not allowed"
                else -> null
            }
            if (reject != null) {
                log.info("tcp6: rejected ${chanName(chan)} from ${addr.hostAddress}: $reject")
                quiet { s.close() }
                return
            }
            if (peer == null) {
                peer = addr
                assemblyStartedMs = clock()
            }
            setOptions(s)
            if (chan == Channel.VIDEO) {
                // A small send buffer keeps the queue in user space: otherwise the kernel hides megabytes of backlog,
                // writes never block, and the drain rate (and any bitrate adaptation built on it) cannot be measured.
                s.sendBufferSize = VIDEO_SNDBUF
            }
            if (chan == DATA_CHAN) {
                dataSocket = s
                Thread({ drainData(s) }, "tcp6-data").apply { isDaemon = true }.start()
                changed.signalAll()
                return
            }
            accepted[chan] = s
            log.debug("tcp6: accepted ${chanName(chan)} from ${addr.hostAddress} (${accepted.size}/${ports.size})")
            changed.signalAll()
        }
    }

    /** The data channel is not used: read it empty so the head unit's send buffer never fills. */
    private fun drainData(s: Socket) {
        val buf = ByteArray(4096)
        try {
            val inp = s.getInputStream()
            while (inp.read(buf) >= 0) {
                // discard
            }
        } catch (_: IOException) {
        }
    }

    private fun chanName(chan: Int) = if (chan == DATA_CHAN) "DATA" else Channel.name(chan)

    companion object {
        private const val DATA_CHAN = 0

        /** SO_SNDBUF of the video socket (the kernel doubles it): ~250 ms at 4 Mbit/s. */
        const val VIDEO_SNDBUF = 64 * 1024

        fun setOptions(s: Socket) {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.setSoLinger(true, 0)
        }

        internal inline fun quiet(f: () -> Unit) {
            try {
                f()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Six TCP sockets in Baidu's wireless format: one socket per channel, no outer header, a reader and a writer thread
 * per channel. A head unit may send VIDEO_HEARTBEAT on the video socket (12 bytes), VW CNS3 into the CMD socket
 * (8 bytes): they are read and counted, not passed to the session. A failure of any socket closes all of them
 * (exactly one onClosed with the channel name in the reason).
 */
class WifiTransport internal constructor(
    private val sockets: Map<Int, Socket>,
    private val ports: Map<Int, Int>,
    override val label: String,
    private val closeListener: () -> Unit,
    private val log: CarLifeLogger = CarLifeLogger.NONE,
    private val clock: () -> Long = ::monotonicMs,
) : Transport {

    override val kind = TransportKind.WIFI_TCP6

    private val queues = sockets.keys.associateWith { LinkedBlockingQueue<ByteArray>() }
    private val videoBytes = AtomicLong()
    private val videoFrames = AtomicInteger()
    /** Orders video enqueues against [dropQueuedVideo], so the counters and ages match what is left. */
    private val videoQueueLock = Any()
    @Volatile private var videoWriteStartedMs = -1L
    private val drain = DrainMeter()
    private val videoAges = VideoAges(clock)
    private val closed = AtomicBoolean(false)
    private val threads = ArrayList<Thread>()
    private val dispatchLock = Any()
    private val txLock = Any()
    private val rx = AtomicLong()
    private val heartbeatCount = AtomicLong()
    @Volatile private var onClosedCb: ((String) -> Unit)? = null

    override val rxBytes: Long get() = rx.get()
    override val queuedVideoBytes: Long get() = videoBytes.get()
    override val queuedVideoFrames: Int get() = videoFrames.get()
    override val videoWriteAgeMs: Long
        get() = videoWriteStartedMs.let { if (it < 0) 0L else (clock() - it).coerceAtLeast(0) }
    override val drainBytesPerSec: Double get() = drain.bytesPerSec
    override val oldestVideoAgeMs: Long get() = videoAges.oldestMs()
    override val linkBusy: Double get() = drain.busyFraction
    override fun queueSize(channel: Int): Int = queues[channel]?.size ?: 0

    /** Heartbeats received from the head unit. */
    val heartbeats: Long get() = heartbeatCount.get()

    override fun start(
        sink: (channel: Int, inner: ByteArray) -> Unit,
        onWritten: (channel: Int, inner: ByteArray) -> Unit,
        onClosed: (reason: String) -> Unit,
    ) {
        onClosedCb = onClosed
        for ((chan, s) in sockets) {
            val n = Channel.name(chan)
            threads += Thread({ writeLoop(chan, s, onWritten) }, "carlife-w-$n").apply { isDaemon = true }
            threads += Thread({ readLoop(chan, s, sink) }, "carlife-r-$n").apply { isDaemon = true }
        }
        for (t in threads) t.start()
    }

    override fun send(channel: Int, inner: ByteArray) {
        if (closed.get()) return
        val q = queues[channel] ?: return
        if (channel == Channel.VIDEO) synchronized(videoQueueLock) {
            videoBytes.addAndGet(inner.size.toLong())
            videoFrames.incrementAndGet()
            videoAges.enqueued()
            q.add(inner)
        } else q.add(inner)
    }

    override fun dropQueuedVideo(): Int = synchronized(videoQueueLock) {
        val queue = queues[Channel.VIDEO] ?: return 0
        var n = 0
        var bytes = 0L
        while (true) {
            val inner = queue.poll() ?: break
            n++
            bytes += inner.size
        }
        videoBytes.addAndGet(-bytes)
        videoFrames.addAndGet(-n)
        videoAges.dropped(n)
        n
    }

    override fun dropQueued(channel: Int, predicate: (ByteArray) -> Boolean): Int {
        if (channel == Channel.VIDEO) return 0
        val queue = queues[channel] ?: return 0
        var dropped = 0
        queue.removeIf { inner -> predicate(inner).also { if (it) dropped++ } }
        return dropped
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeAll()
    }

    private fun fail(chan: Int, why: String) {
        if (!closed.compareAndSet(false, true)) return
        val reason = "tcp6 ${Channel.name(chan)}(${ports[chan]}): $why"
        closeAll()
        onClosedCb?.invoke(reason)
    }

    private fun closeAll() {
        Tcp6Listener.quiet { closeListener() }
        for (s in sockets.values) Tcp6Listener.quiet { s.close() }
        // The current thread is not interrupted: after fail() the whole session shutdown runs on it.
        val me = Thread.currentThread()
        for (t in threads) if (t !== me) t.interrupt()
    }

    private fun readLoop(chan: Int, s: Socket, sink: (Int, ByteArray) -> Unit) {
        try {
            val din = DataInputStream(BufferedInputStream(s.getInputStream(), READ_BUF))
            while (!closed.get()) {
                val inner = InnerCodec.read(chan, din)
                if (inner == null) {
                    fail(chan, "EOF (head unit closed the socket)")
                    return
                }
                rx.addAndGet(inner.size.toLong())
                val hdr = Channel.innerHeaderSize(chan)
                if ((chan == Channel.VIDEO || chan == Channel.CMD) && Wire.u32(inner, hdr - 4) == MsgType.VIDEO_HEARTBEAT) {
                    heartbeatCount.incrementAndGet()
                    continue
                }
                synchronized(dispatchLock) { sink(chan, inner) }
            }
        } catch (e: BadInnerHeader) {
            log.error("tcp6 ${Channel.name(chan)}: bad inner header: ${e.message}")
            fail(chan, "bad header: ${e.message}")
        } catch (_: EOFException) {
            fail(chan, "cut in the middle of a message")
        } catch (e: Exception) {
            if (!closed.get()) fail(chan, "read error: ${e.message}")
        }
    }

    private fun writeLoop(chan: Int, s: Socket, onWritten: (Int, ByteArray) -> Unit) {
        val q = queues.getValue(chan)
        val video = chan == Channel.VIDEO
        try {
            val out = s.getOutputStream()
            while (!closed.get()) {
                val inner = q.take()
                if (video) videoWriteStartedMs = clock()
                val t = System.nanoTime()
                try {
                    out.write(inner)
                    out.flush()
                } finally {
                    if (video) {
                        videoWriteStartedMs = -1L
                        videoBytes.addAndGet(-inner.size.toLong())
                        videoFrames.decrementAndGet()
                        videoAges.written()
                    }
                }
                if (video) drain.onWrite(clock(), true, inner.size, System.nanoTime() - t)
                synchronized(txLock) { onWritten(chan, inner) }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (!closed.get()) fail(chan, "write error: ${e.message}")
        }
    }

    private companion object {
        const val READ_BUF = 64 * 1024
    }
}
