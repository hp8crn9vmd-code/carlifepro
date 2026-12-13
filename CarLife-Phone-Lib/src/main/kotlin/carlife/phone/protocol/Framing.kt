package carlife.phone.protocol

/**
 * Incremental parser of a byte stream with outer headers (USB AOA, debug TCP).
 *
 * Bytes may arrive in pieces of any size; transfer boundaries do not matter. Every complete outer frame goes to the
 * sink as `(channel, inner)`.
 *
 * Resync: an AOA transfer can be lost (stale data from a previous session after the accessory is reopened, or a
 * stalled head unit), which shifts every later frame. On an invalid outer header the parser does not give up for the
 * rest of the session: it skips bytes until a header whose channel, length and inner header all agree, reports the
 * number of skipped bytes through [onResync] and continues. Normal parsing keeps a lenient check, so head units that
 * split one inner message over several outer frames are not affected.
 */
class FrameParser(
    private val onDesync: () -> Unit = {},
    private val onResync: (skipped: Long) -> Unit = {},
) {
    private var buf = ByteArray(32768)
    private var start = 0
    private var end = 0
    private var resyncing = false
    private var skipped = 0L

    /** Number of times the stream lost and regained framing. */
    var resyncs = 0
        private set

    /** True while bytes are being skipped in search of the next valid header. */
    val searching: Boolean get() = resyncing

    /** Feed the next piece of the stream; [sink] is called for every complete frame. */
    fun feed(data: ByteArray, off: Int, n: Int, sink: (channel: Int, inner: ByteArray) -> Unit) {
        ensure(n)
        System.arraycopy(data, off, buf, end, n)
        end += n
        while (true) {
            if (resyncing && !seek()) break
            val have = end - start
            if (have < 8) break
            val chan = Wire.u32(buf, start)
            val len = Wire.u32(buf, start + 4)
            // Channels start at 1. A shifted stream often reads as channel 0 with a large length (the time and type
            // words of a heartbeat), which would stall the parser waiting for bytes that never come. A shifted read of
            // a data message turns its time and type words into a header (channel = time, length = type, at least
            // 128 KiB), so the parser would swallow seconds of real traffic before noticing. Head units never send a
            // single frame that large; one that claims it must prove its inner header.
            val bad = chan < 1 || chan > 0xFF || len < 0 || len > Wire.MAX_OUTER_LEN ||
                (len > MAX_UNVERIFIED_LEN && (strongHeader(start) ?: break) == false)
            if (bad) {
                resyncing = true
                skipped = 0
                onDesync()
                continue
            }
            if (have < 8 + len) break
            val inner = buf.copyOfRange(start + 8, start + 8 + len)
            start += 8 + len
            sink(chan, inner)
        }
        if (start == end) {
            start = 0
            end = 0
        }
    }

    /** Bytes buffered that do not yet form a whole frame. */
    fun pending(): Int = end - start

    /**
     * Skip to the next strong header. True when parsing can continue at [start]; false when more bytes are needed
     * (a possible header is kept at [start], or the last bytes that could still begin one).
     */
    private fun seek(): Boolean {
        while (end - start >= 8) {
            when (strongHeader(start)) {
                true -> {
                    resyncing = false
                    resyncs++
                    onResync(skipped)
                    return true
                }
                null -> return false
                false -> {
                    start++
                    skipped++
                }
            }
        }
        return false
    }

    /** true: a header that cannot be a misaligned read; false: not a header; null: more bytes needed to decide. */
    private fun strongHeader(o: Int): Boolean? {
        val chan = Wire.u32(buf, o)
        if (chan < Channel.CMD || chan > Channel.TOUCH) return false
        val len = Wire.u32(buf, o + 4)
        val cmd = Channel.isCmdStyle(chan)
        val hdr = if (cmd) 8 else 12
        if (len < hdr || len > Wire.MAX_OUTER_LEN) return false
        if (end - o < 8 + hdr) return null
        val i = o + 8
        val declared = if (cmd) Wire.u16(buf, i) else Wire.u32(buf, i)
        val limit = if (cmd) InnerAssembler.MAX_CMD_DECLARED else InnerAssembler.MAX_STREAM_DECLARED
        if (declared < 0 || declared > limit) return false
        if (Wire.u32(buf, i + if (cmd) 4 else 8) ushr 16 != chan) return false
        // A whole message, several messages in one frame, or a header-only frame (body in the following frames).
        return len >= hdr + declared || len == hdr
    }

    private fun ensure(n: Int) {
        if (end + n <= buf.size) return
        val have = end - start
        if (have + n <= buf.size) {
            System.arraycopy(buf, start, buf, 0, have)
        } else {
            val nb = ByteArray(maxOf(buf.size * 2, have + n))
            System.arraycopy(buf, start, nb, 0, have)
            buf = nb
        }
        start = 0
        end = have
    }

    companion object {
        /** Largest frame accepted without an inner-header check: one CMD message (u16 body) with its header. */
        const val MAX_UNVERIFIED_LEN = 8 + 0xFFFF
    }
}

/**
 * Reassembles inner messages per channel when the head unit does not align them with outer frames.
 *
 * Some head units (VW Tharu XR 2026) send an inner header (8 bytes for CMD/TOUCH, 12 for data channels) and its body
 * as separate outer frames. A frame that is exactly a header with declared length > 0 is held, and the following
 * frames of the same channel are appended until the declared length is reached; then one inner message is emitted.
 * The same head unit also packs the other way round: one frame = the tail of a body + several whole messages + the
 * header of the next (for example the end of MODULE_CONTROL, HU_AUTHEN_RESULT and STATISTIC_INFO in 154 bytes). So
 * after a hold the channel is parsed as a stream by declared length, and a frame without a hold is split into several
 * messages when it forms a chain of headers with the right type (upper 16 bits of the type = channel number).
 * Messages that arrive whole in one frame (Honda Vezel) pass unchanged, even with an inconsistent declared length.
 */
class InnerAssembler {
    private val pending = HashMap<Int, ByteArray>()

    fun feed(channel: Int, inner: ByteArray, sink: (channel: Int, inner: ByteArray) -> Unit) {
        val hdrLen = Channel.innerHeaderSize(channel)
        val p = pending.remove(channel)
        if (p != null) {
            drain(channel, p + inner, sink)
            return
        }
        if (inner.size >= hdrLen && headerOk(channel, inner, 0)) {
            val declared = declared(channel, inner, 0)
            if (inner.size == hdrLen && declared > 0) {
                pending[channel] = inner
                return
            }
            if (inner.size > hdrLen + declared && chainOk(channel, inner)) {
                drain(channel, inner, sink)
                return
            }
        }
        sink(channel, inner)
    }

    /** Channels currently waiting for the rest of a message. */
    fun waiting(): Int = pending.size

    /** Drop partial messages, for example after the outer stream lost framing. */
    fun reset() = pending.clear()

    /** Emit every whole message in [buf]; keep an incomplete tail. A broken header mid-stream: the rest goes as is. */
    private fun drain(channel: Int, buf: ByteArray, sink: (channel: Int, inner: ByteArray) -> Unit) {
        val hdrLen = Channel.innerHeaderSize(channel)
        var off = 0
        while (buf.size - off >= hdrLen) {
            if (!headerOk(channel, buf, off)) {
                sink(channel, buf.copyOfRange(off, buf.size))
                return
            }
            val end = off + hdrLen + declared(channel, buf, off)
            if (end > buf.size) break
            sink(channel, buf.copyOfRange(off, end))
            off = end
        }
        if (off < buf.size) pending[channel] = buf.copyOfRange(off, buf.size)
    }

    /** The frame is a chain of messages with valid headers; the last may be incomplete (or a piece of a header). */
    private fun chainOk(channel: Int, buf: ByteArray): Boolean {
        val hdrLen = Channel.innerHeaderSize(channel)
        var off = 0
        while (buf.size - off >= hdrLen) {
            if (!headerOk(channel, buf, off)) return false
            off += hdrLen + declared(channel, buf, off)
        }
        return true
    }

    private fun declared(channel: Int, b: ByteArray, o: Int) =
        if (Channel.isCmdStyle(channel)) Wire.u16(b, o) else Wire.u32(b, o)

    private fun headerOk(channel: Int, b: ByteArray, o: Int): Boolean {
        val cmd = Channel.isCmdStyle(channel)
        val declared = declared(channel, b, o)
        val limit = if (cmd) MAX_CMD_DECLARED else MAX_STREAM_DECLARED
        val type = Wire.u32(b, o + if (cmd) 4 else 8)
        return declared in 0..limit && type ushr 16 == channel
    }

    companion object {
        const val MAX_CMD_DECLARED = 1024 * 1024

        /** Inbound VIDEO/MEDIA/TTS/VR body limit; head unit streams are heartbeats and microphone PCM. */
        const val MAX_STREAM_DECLARED = 4 * 1024 * 1024
    }
}

/**
 * Reassembles a data message that the head unit cuts into several outer frames of one channel. VW CNS2 Delphi sends
 * VR microphone data `[12 + 1024 bytes]` in 256-byte frames: the first with the header, then bare continuation.
 * [feed] returns the whole inner message, or null while it is incomplete.
 */
class DataReassembler(private val maxLen: Int = 64 * 1024) {
    private var buf: ByteArray? = null
    private var have = 0

    /** Messages assembled from pieces. */
    var assembled = 0
        private set

    /** Size of the first piece of the last assembled message. */
    var firstFragment = 0
        private set

    fun feed(inner: ByteArray): ByteArray? {
        val b = buf
        if (b != null) {
            val n = minOf(inner.size, b.size - have)
            System.arraycopy(inner, 0, b, have, n)
            have += n
            if (have < b.size) return null
            buf = null
            assembled++
            return b
        }
        if (inner.size < 12) return inner
        val len = Wire.u32(inner, 0)
        if (len <= inner.size - 12 || len > maxLen) return inner
        val nb = ByteArray(12 + len)
        System.arraycopy(inner, 0, nb, 0, inner.size)
        buf = nb
        have = inner.size
        firstFragment = inner.size
        return null
    }

    fun reset() {
        buf = null
        have = 0
    }
}
