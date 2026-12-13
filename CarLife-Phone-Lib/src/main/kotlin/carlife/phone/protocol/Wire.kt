package carlife.phone.protocol

/** A parsed CMD or TOUCH message: 8-byte inner header `[length u16][reserved u16][type u32]` + body. */
class CmdMsg(
    val type: Int,
    /** The reserved word; zero on every known head unit. */
    val reserved: Int,
    /** Body length declared in the header. */
    val declaredLength: Int,
    val body: ByteArray,
    /** The frame held fewer body bytes than [declaredLength]. */
    val truncated: Boolean,
)

/** A parsed VIDEO, MEDIA, TTS or VR message: 12-byte inner header `[length u32][timestamp u32][type u32]` + data. */
class DataMsg(
    val type: Int,
    val timestamp: Int,
    val declaredLength: Int,
    val data: ByteArray,
    val truncated: Boolean,
)

/** Byte-level encoding of CarLife frames. All integers are big-endian. */
object Wire {
    /**
     * Largest single bulk write. Baidu's head unit and the Android `f_accessory` driver expect the 8-byte outer header
     * as its own write followed by the body in pieces of at most 16 KiB.
     */
    const val CHUNK = 16384

    /**
     * Upper bound of one inbound outer frame (USB AOA / debug TCP). A head unit only sends control messages, touch,
     * heartbeats and microphone PCM, so 8 MiB leaves a wide margin while a corrupt or hostile length cannot make
     * the parser buffer tens of megabytes.
     */
    const val MAX_OUTER_LEN = 8 * 1024 * 1024

    fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    fun u32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    fun putU16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v shr 8).toByte()
        b[o + 1] = v.toByte()
    }

    fun putU32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v shr 24).toByte()
        b[o + 1] = (v shr 16).toByte()
        b[o + 2] = (v shr 8).toByte()
        b[o + 3] = v.toByte()
    }

    /** Outer header `[channel u32][length u32]` (USB AOA and the debug TCP stream only). */
    fun outerHeader(channel: Int, innerLength: Int): ByteArray {
        val h = ByteArray(8)
        putU32(h, 0, channel)
        putU32(h, 4, innerLength)
        return h
    }

    /** Inner CMD/TOUCH message: `[length u16][0 u16][type u32]` + body. */
    fun cmdInner(type: Int, body: ByteArray?): ByteArray {
        val n = body?.size ?: 0
        require(n <= 0xFFFF) { "CMD body too long: $n" }
        val m = ByteArray(8 + n)
        putU16(m, 0, n)
        putU32(m, 4, type)
        if (body != null) System.arraycopy(body, 0, m, 8, n)
        return m
    }

    /** Inner VIDEO/MEDIA/TTS/VR message: `[length u32][timestamp u32][type u32]` + data. */
    fun dataInner(type: Int, timestamp: Int, data: ByteArray?): ByteArray {
        val n = data?.size ?: 0
        val m = ByteArray(12 + n)
        putU32(m, 0, n)
        putU32(m, 4, timestamp)
        putU32(m, 8, type)
        if (data != null) System.arraycopy(data, 0, m, 12, n)
        return m
    }

    /**
     * The writes for one message on a stream with outer headers: the 8-byte outer header as one write, then the
     * inner message in pieces of at most [CHUNK] bytes. This is what Baidu's head unit does and what `f_accessory`
     * is built for.
     */
    fun writeSequence(channel: Int, inner: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(2 + inner.size / CHUNK)
        out.add(outerHeader(channel, inner.size))
        var p = 0
        while (p < inner.size) {
            val n = minOf(CHUNK, inner.size - p)
            out.add(inner.copyOfRange(p, p + n))
            p += n
        }
        return out
    }

    /**
     * The writes the Baidu phone app itself makes (`AoaWriteTransport`): the outer header as one write and the whole
     * inner message as a second write of any size. Required by Mobis CCNC head units.
     */
    fun writeWhole(channel: Int, inner: ByteArray): List<ByteArray> =
        if (inner.isEmpty()) listOf(outerHeader(channel, 0)) else listOf(outerHeader(channel, inner.size), inner)

    fun parseCmd(inner: ByteArray): CmdMsg? {
        if (inner.size < 8) return null
        val len = u16(inner, 0)
        val reserved = u16(inner, 2)
        val type = u32(inner, 4)
        val avail = inner.size - 8
        val n = minOf(len, avail)
        return CmdMsg(type, reserved, len, inner.copyOfRange(8, 8 + n), len > avail)
    }

    fun parseData(inner: ByteArray): DataMsg? {
        if (inner.size < 12) return null
        val len = u32(inner, 0)
        val time = u32(inner, 4)
        val type = u32(inner, 8)
        val avail = inner.size - 12
        val n = if (len < 0) avail else minOf(len, avail)
        return DataMsg(type, time, len, inner.copyOfRange(12, 12 + n), len < 0 || len > avail)
    }

    /** Type field of an inner message on [channel], or null when the message is shorter than its header. */
    fun typeOf(channel: Int, inner: ByteArray): Int? {
        val h = Channel.innerHeaderSize(channel)
        return if (inner.size < h) null else u32(inner, h - 4)
    }
}
