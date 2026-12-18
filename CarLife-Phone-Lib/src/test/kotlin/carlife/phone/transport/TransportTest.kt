package carlife.phone.transport

import carlife.phone.protocol.Channel
import carlife.phone.protocol.InnerAssembler
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.Wire
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransportTest {

    // ---------------- StreamTransport: what goes to USB, byte for byte ----------------

    /** Records every write() separately and counts flushes. */
    private class RecordingOut : OutputStream() {
        val calls: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        @Volatile var flushes = 0
        override fun write(b: Int) {
            calls += byteArrayOf(b.toByte())
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            calls += b.copyOfRange(off, off + len)
        }
        override fun flush() {
            flushes++
        }
    }

    private class BlockingIn : InputStream() {
        val latch = CountDownLatch(1)
        override fun read(): Int {
            latch.await()
            return -1
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            latch.await()
            return -1
        }
        override fun close() = latch.countDown()
    }

    @Test
    fun streamWritesExactlyTheWriteSequence() {
        val out = RecordingOut()
        val t = StreamTransport(BlockingIn(), out, TransportKind.USB_AOA, "test")
        val written = CountDownLatch(3)
        t.start({ _, _ -> }, { _, _ -> written.countDown() }, { })
        val cmd = Wire.cmdInner(MsgType.MD_INFO, ByteArray(300) { it.toByte() })
        val video = Wire.dataInner(MsgType.VIDEO_DATA, 7, ByteArray(40_000) { (it * 31).toByte() })
        val media = Wire.dataInner(MsgType.MEDIA_DATA, 1, ByteArray(4096))
        t.send(Channel.CMD, cmd)
        t.send(Channel.VIDEO, video)
        t.send(Channel.MEDIA, media)
        assertTrue(written.await(5, TimeUnit.SECONDS))
        val expected = Wire.writeSequence(Channel.CMD, cmd) + Wire.writeSequence(Channel.VIDEO, video) +
            Wire.writeSequence(Channel.MEDIA, media)
        assertEquals("number of write() calls", expected.size, out.calls.size)
        for (i in expected.indices) assertArrayEquals("write #$i", expected[i], out.calls[i])
        assertEquals("one flush per message", 3, out.flushes)
        assertEquals(0L, t.queuedVideoBytes)
        assertEquals(0, t.queuedVideoFrames)
        t.close()
    }

    @Test
    fun wholeWritesSendTheInnerMessageInOneWrite() {
        val out = RecordingOut()
        val t = StreamTransport(BlockingIn(), out, TransportKind.USB_AOA, "test")
        t.setWholeWrites(true)
        val written = CountDownLatch(1)
        t.start({ _, _ -> }, { _, _ -> written.countDown() }, { })
        val video = Wire.dataInner(MsgType.VIDEO_DATA, 7, ByteArray(40_000))
        t.send(Channel.VIDEO, video)
        assertTrue(written.await(5, TimeUnit.SECONDS))
        assertEquals(2, out.calls.size)
        assertArrayEquals(Wire.outerHeader(Channel.VIDEO, video.size), out.calls[0])
        assertArrayEquals(video, out.calls[1])
        t.close()
    }

    @Test
    fun queuedVideoIsDroppedButNotTheMessageBeingWritten() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val out = RecordingOut()
        val blocking = object : OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 8000) { writing.countDown(); release.await() }
                out.write(b, off, len)
            }
        }
        val now = java.util.concurrent.atomic.AtomicLong(1_000L)
        val t = StreamTransport(BlockingIn(), blocking, TransportKind.USB_AOA, "test", clock = { now.get() })
        val written = Collections.synchronizedList(ArrayList<Int>())
        t.start({ _, _ -> }, { ch, inner -> written += if (ch == Channel.VIDEO) inner.size else -1 }, { })
        val first = Wire.dataInner(MsgType.VIDEO_DATA, 1, ByteArray(8000 - 12))
        t.send(Channel.VIDEO, first)
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        t.send(Channel.VIDEO, Wire.dataInner(MsgType.VIDEO_DATA, 2, ByteArray(500)))
        t.send(Channel.CMD, Wire.cmdInner(MsgType.FOREGROUND, null))
        t.send(Channel.VIDEO, Wire.dataInner(MsgType.VIDEO_DATA, 3, ByteArray(600)))
        now.addAndGet(800)
        assertEquals(3, t.queuedVideoFrames)
        assertEquals(800L, t.oldestVideoAgeMs)
        assertEquals(2, t.dropQueuedVideo())
        assertEquals(1, t.queuedVideoFrames)
        assertEquals(8000L, t.queuedVideoBytes)
        assertEquals(0L, t.oldestVideoAgeMs) // the message being written belongs to the old picture: its age restarts
        now.addAndGet(50)
        assertEquals(50L, t.oldestVideoAgeMs)
        release.countDown()
        val end = System.currentTimeMillis() + 5000
        while (written.size < 2 && System.currentTimeMillis() < end) Thread.sleep(5)
        assertEquals(listOf(8000, -1), written.toList()) // the message being written finished, the command stayed
        assertEquals(0, t.queuedVideoFrames)
        assertEquals(0L, t.queuedVideoBytes)
        assertEquals(0L, t.oldestVideoAgeMs)
        assertEquals(0, t.dropQueuedVideo())
        t.close()
    }

    @Test
    fun slowVideoWriteLowersTheDrainRateWithoutWaitingForAWindow() {
        val firstChunk = CountDownLatch(1)
        val release = CountDownLatch(1)
        val chunks = java.util.concurrent.atomic.AtomicInteger()
        val out = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 8) return // outer header
                if (chunks.incrementAndGet() == 2) {
                    firstChunk.countDown()
                    release.await()
                }
            }
        }
        val now = java.util.concurrent.atomic.AtomicLong(1_000L)
        val t = StreamTransport(BlockingIn(), out, TransportKind.USB_AOA, "test", clock = { now.get() })
        val written = CountDownLatch(1)
        t.start({ _, _ -> }, { _, _ -> written.countDown() }, { })
        assertEquals(0.0, t.drainBytesPerSec, 0.0)
        t.send(Channel.VIDEO, Wire.dataInner(MsgType.VIDEO_DATA, 7, ByteArray(40_000)))
        assertTrue(firstChunk.await(5, TimeUnit.SECONDS))
        now.addAndGet(StreamTransport.PROGRESS_MIN_MS - 1)
        assertEquals(0.0, t.drainBytesPerSec, 0.0) // too early to judge
        now.addAndGet(101 - StreamTransport.PROGRESS_MIN_MS)
        assertEquals(StreamTransport.PROGRESS_MIN_MS + 50, t.oldestVideoAgeMs)
        assertEquals(Wire.CHUNK * 10.0, t.drainBytesPerSec, 1.0) // one 16 KiB chunk in 100 ms
        release.countDown()
        assertTrue(written.await(5, TimeUnit.SECONDS))
        assertEquals(0L, t.oldestVideoAgeMs)
        assertEquals((40_000 + 12) * 10.0, t.drainBytesPerSec, 1.0) // the whole slow write (100 ms) is remembered
        t.close()
    }

    @Test
    fun blockedVideoWriteStaysVisibleUntilItCompletes() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val out = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                release.await()
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                entered.countDown()
                release.await()
            }
        }
        val now = java.util.concurrent.atomic.AtomicLong(1_000L)
        val t = StreamTransport(BlockingIn(), out, TransportKind.USB_AOA, "test", clock = { now.get() })
        val written = CountDownLatch(1)
        t.start({ _, _ -> }, { _, _ -> written.countDown() }, { })
        val video = Wire.dataInner(MsgType.VIDEO_DATA, 7, ByteArray(1000))
        t.send(Channel.VIDEO, video)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(video.size.toLong(), t.queuedVideoBytes)
        assertEquals(1, t.queuedVideoFrames)
        now.addAndGet(6_000)
        assertEquals(6_000L, t.videoWriteAgeMs)
        release.countDown()
        assertTrue(written.await(5, TimeUnit.SECONDS))
        assertEquals(0L, t.queuedVideoBytes)
        assertEquals(0L, t.videoWriteAgeMs)
        t.close()
    }

    @Test
    fun dropQueuedRemovesOnlyMatchingMediaData() {
        // the writer is not started: everything stays queued
        val t = StreamTransport(BlockingIn(), RecordingOut(), TransportKind.USB_AOA, "test")
        val data = Wire.dataInner(MsgType.MEDIA_DATA, 1, ByteArray(4096))
        val pause = Wire.dataInner(MsgType.MEDIA_PAUSE, 0, ByteArray(0))
        val tts = Wire.dataInner(MsgType.TTS_DATA, 1, ByteArray(512))
        val video = Wire.dataInner(MsgType.VIDEO_DATA, 7, ByteArray(1000))
        t.send(Channel.MEDIA, data)
        t.send(Channel.VIDEO, video)
        t.send(Channel.MEDIA, data)
        t.send(Channel.TTS, tts)
        t.send(Channel.MEDIA, pause)
        val dropped = t.dropQueued(Channel.MEDIA) { it.size >= 12 && Wire.u32(it, 8) == MsgType.MEDIA_DATA }
        assertEquals(2, dropped)
        assertEquals(3, t.queueSize(Channel.MEDIA))
        assertEquals(1, t.queuedVideoFrames)
        assertEquals(0, t.dropQueued(Channel.VIDEO) { true })
        t.close()
    }

    @Test
    fun streamReadsFramesAndReportsEof() {
        val pin = PipedInputStream(1 shl 16)
        val pout = PipedOutputStream(pin)
        var fdClosed = false
        val t = StreamTransport(pin, ByteArrayOutputStream(), TransportKind.USB_AOA, "test", closeAction = { fdClosed = true })
        val got = Collections.synchronizedList(ArrayList<Pair<Int, ByteArray>>())
        val reason = AtomicReference<String>()
        val closedLatch = CountDownLatch(1)
        t.start({ c, i -> got += c to i }, { _, _ -> }, { reason.set(it); closedLatch.countDown() })
        val ver = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, byteArrayOf(8, 2, 16, 0))
        val hb = Wire.dataInner(MsgType.VIDEO_HEARTBEAT, 0, null)
        val wire = Wire.outerHeader(Channel.CMD, ver.size) + ver + Wire.outerHeader(Channel.VIDEO, hb.size) + hb
        for (b in wire) pout.write(b.toInt()) // one byte at a time: read boundaries do not matter
        pout.close()
        assertTrue(closedLatch.await(5, TimeUnit.SECONDS))
        assertEquals("read EOF (head unit disconnected)", reason.get())
        assertEquals(2, got.size)
        assertEquals(Channel.CMD, got[0].first)
        assertArrayEquals(ver, got[0].second)
        assertEquals(Channel.VIDEO, got[1].first)
        assertEquals(wire.size.toLong(), t.rxBytes)
        assertTrue("a failed link releases the descriptor", fdClosed)
        t.close()
    }

    @Test
    fun closeDoesNotCallOnClosed() {
        val t = StreamTransport(BlockingIn(), ByteArrayOutputStream(), TransportKind.USB_AOA, "test")
        var calls = 0
        t.start({ _, _ -> }, { _, _ -> }, { calls++ })
        t.close()
        t.close()
        Thread.sleep(100)
        assertEquals(0, calls)
    }

    // ---------------- InnerCodec: inner messages without an outer header ----------------

    /** One byte per read(): header and body are assembled from pieces. */
    private class Trickle(private val b: ByteArray) : InputStream() {
        private var p = 0
        override fun read(): Int = if (p < b.size) b[p++].toInt() and 0xFF else -1
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (p >= b.size) return -1
            buf[off] = b[p++]
            return 1
        }
    }

    @Test
    fun codecReadsCmdStream() {
        val a = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, byteArrayOf(8, 2, 16, 0))
        val b = Wire.cmdInner(MsgType.HU_INFO, ByteArray(700) { 1 })
        val c = Wire.cmdInner(MsgType.VIDEO_ENCODER_START, null)
        val got = InnerCodec.readAll(Channel.CMD, Trickle(a + b + c))
        assertEquals(3, got.size)
        assertArrayEquals(a, got[0])
        assertArrayEquals(b, got[1])
        assertArrayEquals(c, got[2])
    }

    @Test
    fun codecReadsDataStream() {
        val hb = Wire.dataInner(MsgType.VIDEO_HEARTBEAT, 0, null)
        val frame = Wire.dataInner(MsgType.VIDEO_DATA, 5, ByteArray(100_000) { it.toByte() })
        val got = InnerCodec.readAll(Channel.VIDEO, ByteArrayInputStream(hb + frame + hb))
        assertEquals(3, got.size)
        assertArrayEquals(frame, got[1])
        val mic = Wire.dataInner(MsgType.VR_MIC_DATA, 0, ByteArray(640))
        assertArrayEquals(mic, InnerCodec.readAll(Channel.VR, Trickle(mic)).single())
    }

    @Test
    fun codecRejectsForeignType() {
        val wrong = Wire.cmdInner(MsgType.HU_INFO, byteArrayOf(1, 2))
        try {
            InnerCodec.readAll(Channel.TOUCH, ByteArrayInputStream(wrong))
            fail()
        } catch (e: BadInnerHeader) {
            assertTrue(e.message!!.contains("TOUCH"))
        }
    }

    @Test
    fun codecSkipsHeartbeatOnCmd() {
        // VW CNS3: VIDEO_HEARTBEAT with length 0 in the CMD socket as an 8-byte CMD frame
        val hb = Wire.cmdInner(MsgType.VIDEO_HEARTBEAT, null)
        val a = Wire.cmdInner(MsgType.CAR_VELOCITY, ByteArray(12) { 3 })
        val b = Wire.cmdInner(MsgType.VIDEO_ENCODER_START, null)
        val want = listOf(hb, a, hb, b, hb).map { it.toList() }
        val wire = hb + a + hb + b + hb
        for (s in listOf<InputStream>(ByteArrayInputStream(wire), Trickle(wire))) {
            assertEquals(want, InnerCodec.readAll(Channel.CMD, BufferedInputStream(s)).map { it.toList() })
        }
        // a 12-byte video heartbeat [0][type][time] in the CMD socket: the tail is skipped, the stream stays aligned
        val hb12 = ByteArray(12)
        Wire.putU32(hb12, 4, MsgType.VIDEO_HEARTBEAT)
        Wire.putU32(hb12, 8, 0x12345678)
        val got = InnerCodec.readAll(Channel.CMD, BufferedInputStream(ByteArrayInputStream(hb12 + a + b)))
        assertEquals(3, got.size)
        assertArrayEquals(a, got[1])
        assertArrayEquals(b, got[2])
    }

    @Test
    fun codecRejectsHeartbeatWithBodyOnCmd() {
        try {
            InnerCodec.readAll(Channel.CMD, ByteArrayInputStream(Wire.cmdInner(MsgType.VIDEO_HEARTBEAT, ByteArray(4))))
            fail()
        } catch (e: BadInnerHeader) {
            assertTrue(e.message!!.contains("channel CMD"))
        }
    }

    @Test
    fun codecRejectsHugeLength() {
        val h = ByteArray(12)
        Wire.putU32(h, 0, InnerAssembler.MAX_STREAM_DECLARED + 1)
        Wire.putU32(h, 8, MsgType.VIDEO_DATA)
        try {
            InnerCodec.readAll(Channel.VIDEO, ByteArrayInputStream(h))
            fail()
        } catch (e: BadInnerHeader) {
            assertTrue(e.message!!.contains("length"))
        }
        Wire.putU32(h, 0, -5)
        try {
            InnerCodec.readAll(Channel.VIDEO, ByteArrayInputStream(h))
            fail()
        } catch (_: BadInnerHeader) {
        }
        val small = ByteArray(32) { it.toByte() }
        val ok = ByteArray(12).also { Wire.putU32(it, 0, small.size); Wire.putU32(it, 8, MsgType.VIDEO_HEARTBEAT) } + small
        assertEquals(44, InnerCodec.read(Channel.VIDEO, DataInputStream(ByteArrayInputStream(ok)))!!.size)
    }

    @Test
    fun codecEofSemantics() {
        assertNull(InnerCodec.read(Channel.CMD, DataInputStream(ByteArrayInputStream(ByteArray(0)))))
        val m = Wire.cmdInner(MsgType.HU_INFO, ByteArray(50))
        for (cut in listOf(3, 8, 20)) {
            try {
                InnerCodec.read(Channel.CMD, DataInputStream(ByteArrayInputStream(m.copyOf(cut))))
                fail("cut=$cut")
            } catch (_: EOFException) {
            }
        }
    }

    // ---------------- Tcp6Listener + WifiTransport on loopback ----------------

    private val zeroPorts = Tcp6Ports.DEFAULT.mapValues { 0 }

    private class Hu(val socks: Map<Int, Socket>) {
        fun send(chan: Int, inner: ByteArray) {
            socks.getValue(chan).getOutputStream().apply { write(inner); flush() }
        }

        fun readExactly(chan: Int, n: Int): ByteArray {
            val b = ByteArray(n)
            DataInputStream(socks.getValue(chan).getInputStream()).readFully(b)
            return b
        }

        fun close() = socks.values.forEach { runCatching { it.close() } }
    }

    private val dataChan = 0

    private fun connect(l: Tcp6Listener, chans: Collection<Int>): Map<Int, Socket> =
        chans.associateWith { c ->
            Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), l.boundPort(c)), 2000) }
        }

    private fun up(): Triple<Tcp6Listener, WifiTransport, Hu> {
        val l = Tcp6Listener(InetAddress.getLoopbackAddress(), zeroPorts, dataPort = 0).open()
        val hu = Hu(connect(l, Tcp6Ports.DEFAULT.keys))
        val t = l.await(5000, "test")
        return Triple(l, t, hu)
    }

    private fun assertPeerClosed(socket: Socket) {
        socket.soTimeout = 2000
        assertEquals(-1, try { socket.getInputStream().read() } catch (_: SocketException) { -1 })
    }

    @Test
    fun tcp6RoundTripWithoutOuterHeader() {
        val (_, t, hu) = up()
        val got = Collections.synchronizedList(ArrayList<Pair<Int, ByteArray>>())
        val two = CountDownLatch(2)
        t.start({ c, i -> got += c to i; two.countDown() }, { _, _ -> }, { })
        try {
            val ver = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, byteArrayOf(8, 2, 16, 0))
            val touch = Wire.cmdInner(MsgType.TOUCH_ACTION, byteArrayOf(8, 0, 16, 10, 24, 20))
            hu.send(Channel.VIDEO, Wire.dataInner(MsgType.VIDEO_HEARTBEAT, 0, null)) // read and counted, not dispatched
            hu.send(Channel.CMD, ver)
            hu.send(Channel.TOUCH, touch)
            assertTrue(two.await(5, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertEquals(2, got.size)
            assertEquals(1L, t.heartbeats)
            val byChan = got.associate { it.first to it.second }
            assertArrayEquals(ver, byChan[Channel.CMD])
            assertArrayEquals(touch, byChan[Channel.TOUCH])

            val match = Wire.cmdInner(MsgType.PROTOCOL_VERSION_MATCH_STATUS, byteArrayOf(8, 1))
            val frame = Wire.dataInner(MsgType.VIDEO_DATA, 3, ByteArray(70_000) { it.toByte() })
            t.send(Channel.CMD, match)
            t.send(Channel.VIDEO, frame)
            assertArrayEquals("CMD socket: bare inner message", match, hu.readExactly(Channel.CMD, match.size))
            assertArrayEquals("VIDEO socket: bare inner message", frame, hu.readExactly(Channel.VIDEO, frame.size))
        } finally {
            t.close()
            hu.close()
        }
    }

    @Test
    fun tcp6SecondConnectionOnTheSamePortIsRejected() {
        val (l, t, hu) = up()
        t.start({ _, _ -> }, { _, _ -> }, { })
        try {
            val dup = Socket()
            dup.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), l.boundPort(Channel.CMD)), 2000)
            assertPeerClosed(dup)
            dup.close()
            t.send(Channel.CMD, Wire.cmdInner(MsgType.FOREGROUND, null))
            assertEquals(8, hu.readExactly(Channel.CMD, 8).size)
        } finally {
            t.close()
            hu.close()
        }
    }

    @Test
    fun tcp6OneSocketClosedClosesEverythingOnce() {
        val (_, t, hu) = up()
        val reason = AtomicReference<String>()
        val done = CountDownLatch(1)
        var calls = 0
        t.start({ _, _ -> }, { _, _ -> }, { calls++; reason.set(it); done.countDown() })
        try {
            hu.socks.getValue(Channel.TOUCH).close()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(reason.get(), reason.get().startsWith("tcp6 TOUCH("))
            assertPeerClosed(hu.socks.getValue(Channel.CMD))
            t.close()
            Thread.sleep(100)
            assertEquals("onClosed exactly once", 1, calls)
        } finally {
            hu.close()
        }
    }

    @Test
    fun tcp6BadHeaderClosesWithReason() {
        val (_, t, hu) = up()
        val reason = AtomicReference<String>()
        val done = CountDownLatch(1)
        t.start({ _, _ -> }, { _, _ -> }, { reason.set(it); done.countDown() })
        try {
            hu.send(Channel.MEDIA, Wire.dataInner(MsgType.VIDEO_DATA, 0, ByteArray(4))) // video type on the MEDIA socket
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(reason.get(), reason.get().startsWith("tcp6 MEDIA(") && "bad header" in reason.get())
        } finally {
            t.close()
            hu.close()
        }
    }

    @Test
    fun abortingAnIncompleteConnectionClosesAcceptedChannels() {
        val listener = Tcp6Listener(InetAddress.getLoopbackAddress(), zeroPorts, dataPort = null).open()
        val hu = Hu(connect(listener, listOf(Channel.CMD, Channel.VIDEO)))
        try {
            Thread.sleep(200) // let the accept threads take both sockets
            listener.abort()
            try {
                listener.await(500, "cancelled")
                fail("an aborted attempt must never connect")
            } catch (_: LinkSetupException) {
            }
            for (socket in hu.socks.values) assertPeerClosed(socket)
        } finally {
            listener.close()
            hu.close()
        }
    }

    @Test
    fun partialAssemblyExpiresThenANewAttemptConnects() {
        var filterCalls = 0
        val listener = Tcp6Listener(
            InetAddress.getLoopbackAddress(), zeroPorts, dataPort = 0,
            peerOk = { filterCalls++; true }, assemblyTimeoutMs = 350,
        ).open()
        val partial = Hu(connect(listener, listOf(Channel.CMD, Channel.VIDEO, dataChan)))
        val ready = AtomicReference<WifiTransport?>()
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val waiter = Thread {
            try {
                ready.set(listener.await(5000, "retry"))
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                done.countDown()
            }
        }.apply { start() }
        var replacement: Hu? = null
        try {
            for (socket in partial.socks.values) assertPeerClosed(socket)
            assertNull(listener.peerAddress)
            assertEquals("waiting continues after a failed assembly", 1L, done.count)
            val fresh = Hu(connect(listener, Tcp6Ports.DEFAULT.keys)).also { replacement = it }
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals("the new attempt passes the peer filter again", 2, filterCalls)
            val transport = checkNotNull(ready.get())
            transport.start({ _, _ -> }, { _, _ -> }, { })
            val command = Wire.cmdInner(MsgType.FOREGROUND, null)
            transport.send(Channel.CMD, command)
            assertArrayEquals(command, fresh.readExactly(Channel.CMD, command.size))
        } finally {
            ready.get()?.close()
            listener.abort()
            partial.close()
            replacement?.close()
            waiter.join(1000)
        }
    }

    @Test
    fun tcp6TimeoutNamesMissingSockets() {
        val l = Tcp6Listener(InetAddress.getLoopbackAddress(), zeroPorts, dataPort = null).open()
        val hu = Hu(connect(l, listOf(Channel.CMD, Channel.VIDEO, Channel.MEDIA)))
        try {
            l.await(700, "test")
            fail()
        } catch (e: LinkSetupException) {
            assertTrue(e.message, "3/6" in e.message!!)
            assertTrue(e.message, "TTS(0)" in e.message!! && "VR(0)" in e.message!! && "TOUCH(0)" in e.message!!)
        } finally {
            hu.close()
        }
    }

    @Test
    fun tcp6PeerFilterRejectsForeignPeers() {
        val l = Tcp6Listener(InetAddress.getLoopbackAddress(), zeroPorts, dataPort = null, peerOk = { false }).open()
        val s = Socket()
        try {
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), l.boundPort(Channel.CMD)), 2000)
            assertPeerClosed(s)
        } finally {
            s.close()
            l.abort()
        }
    }

    // ---------------- hotspot discovery ----------------

    private fun v4(s: String) = InetAddress.getByName(s) as Inet4Address

    @Test
    fun subnetMembershipAndHosts() {
        val ap = LanIface("wlan2", v4("192.168.43.1"), 24, v4("192.168.43.255"))
        assertTrue(ap.contains(v4("192.168.43.17")))
        assertFalse(ap.contains(v4("192.168.44.17")))
        assertFalse(ap.contains(v4("10.0.0.5")))
        val wide = LanIface("ap0", v4("10.20.30.40"), 16, v4("10.20.255.255"))
        assertTrue(wide.contains(v4("10.20.1.2")))
        assertFalse(wide.contains(v4("10.21.1.2")))
        val h = ap.hosts()
        assertEquals("254 hosts without our own", 253, h.size)
        assertFalse(h.contains(v4("192.168.43.1")))
        assertFalse(h.contains(v4("192.168.43.0")))
        assertFalse(h.contains(v4("192.168.43.255")))
        assertTrue(h.contains(v4("192.168.43.254")))
        assertEquals(5, LanIface("x", v4("10.0.0.1"), 29, v4("10.0.0.7")).hosts().size)
        assertTrue("no sweep of a /16", wide.hosts().isEmpty())
    }

    @Test
    fun interfaceNames() {
        for (n in listOf("wlan0", "wlan1", "wlan2", "ap0", "swlan0", "eth0")) assertTrue(n, LanIface.eligibleName(n))
        for (n in listOf("rmnet_data0", "ccmni1", "lo", "dummy0", "tun0", "p2p-wlan0-0", "v4-rmnet_data0")) {
            assertFalse(n, LanIface.eligibleName(n))
        }
        assertFalse(LanIface.sweepName("wlan0"))
        assertTrue(LanIface.sweepName("wlan2"))
    }

    @Test
    fun beaconCodec() {
        assertArrayEquals("CarlifeHost".toByteArray(), BeaconCodec.BEACON)
        val probe = """{"carlifehost":"carlife","deviceInfo":{}}""".toByteArray()
        assertTrue(BeaconCodec.isProbe(probe, probe.size))
        assertFalse("case matters", BeaconCodec.isProbe("CarlifeHost".toByteArray(), 11))
        assertFalse(BeaconCodec.isProbe(probe, 5))
    }

    @Test
    fun beaconAndResponderOnLoopback() {
        val lo = LanIface("wlan9", v4("127.0.0.1"), 30, v4("127.0.0.1")) // broadcast = loopback: the beacon comes here
        DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { hu ->
            hu.soTimeout = 3000
            val b = HotspotBeacon(ifaces = { listOf(lo) }, intervalMs = 100, sweepMs = 60_000, beaconPort = hu.localPort, probePort = 0)
            b.start()
            try {
                val buf = ByteArray(64)
                val p = DatagramPacket(buf, buf.size)
                hu.receive(p)
                assertEquals("CarlifeHost", String(buf, 0, p.length))
                var port = -1
                for (i in 0 until 50) {
                    port = b.probePortBound
                    if (port > 0) break
                    Thread.sleep(20)
                }
                val q = """{"carlifehost":"carlife"}""".toByteArray()
                hu.send(DatagramPacket(q, q.size, InetAddress.getLoopbackAddress(), port))
                while (true) {
                    val r = DatagramPacket(buf, buf.size)
                    hu.receive(r)
                    val s = String(buf, 0, r.length)
                    if (s == "CarlifeHost") continue // the beacon keeps coming
                    assertEquals(String(BeaconCodec.READY), s)
                    break
                }
                assertEquals(listOf(lo), b.current)
            } finally {
                b.stop("test")
            }
            assertTrue(b.sent > 0)
            assertEquals(1L, b.probes)
        }
    }
}
