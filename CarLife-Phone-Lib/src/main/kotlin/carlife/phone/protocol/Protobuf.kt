package carlife.phone.protocol

import java.io.ByteArrayOutputStream

/**
 * Minimal proto2 writer. CarLife messages are simple (varints, strings, nested messages), so the library carries no
 * protobuf runtime or code generator. The field numbers come from Baidu's `.proto` files
 * (`CarLife-Vehicle-Lib/LibSource/protobuf/proto`).
 */
class PbWriter {
    private val out = ByteArrayOutputStream()

    private fun rawVarint(value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun tag(field: Int, wire: Int) = rawVarint(((field shl 3) or wire).toLong())

    /** int32: negative values are written as a 10-byte sign-extended varint, as protoc does. */
    fun int32(field: Int, v: Int): PbWriter {
        tag(field, 0)
        rawVarint(v.toLong())
        return this
    }

    fun int64(field: Int, v: Long): PbWriter {
        tag(field, 0)
        rawVarint(v)
        return this
    }

    fun bool(field: Int, v: Boolean): PbWriter = int32(field, if (v) 1 else 0)

    fun bytes(field: Int, b: ByteArray): PbWriter {
        tag(field, 2)
        rawVarint(b.size.toLong())
        out.write(b, 0, b.size)
        return this
    }

    fun string(field: Int, s: String): PbWriter = bytes(field, s.toByteArray(Charsets.UTF_8))

    fun message(field: Int, m: PbWriter): PbWriter = bytes(field, m.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** One field of a parsed message. [wire]: 0 varint, 1 fixed64, 2 length-delimited, 5 fixed32. */
class PbField(val number: Int, val wire: Int, val num: Long, val data: ByteArray?)

/** Minimal proto2 reader for messages from the head unit. */
object PbReader {
    /** Fields in wire order; null when the bytes are not protobuf (truncated, unknown wire type). */
    fun parse(b: ByteArray): List<PbField>? {
        val res = ArrayList<PbField>()
        var p = 0
        fun varint(): Long? {
            var shift = 0
            var r = 0L
            while (p < b.size && shift < 70) {
                val x = b[p++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
            }
            return null
        }
        while (p < b.size) {
            val t = varint() ?: return null
            val wire = (t and 7).toInt()
            val field = (t ushr 3).toInt()
            if (field == 0) return null
            when (wire) {
                0 -> res.add(PbField(field, 0, varint() ?: return null, null))
                1 -> {
                    if (p + 8 > b.size) return null
                    var v = 0L
                    for (i in 0 until 8) v = v or ((b[p + i].toLong() and 0xFF) shl (8 * i))
                    p += 8
                    res.add(PbField(field, 1, v, null))
                }
                2 -> {
                    val l = varint() ?: return null
                    if (l < 0 || l > (b.size - p).toLong()) return null
                    res.add(PbField(field, 2, 0, b.copyOfRange(p, p + l.toInt())))
                    p += l.toInt()
                }
                5 -> {
                    if (p + 4 > b.size) return null
                    var v = 0L
                    for (i in 0 until 4) v = v or ((b[p + i].toLong() and 0xFF) shl (8 * i))
                    p += 4
                    res.add(PbField(field, 5, v, null))
                }
                else -> return null
            }
        }
        return res
    }

    /** First varint field [number] as int32. */
    fun int(fields: List<PbField>, number: Int): Int? =
        fields.firstOrNull { it.number == number && it.wire == 0 }?.num?.toInt()

    /** First varint field [number] as a raw 64-bit value. */
    fun long(fields: List<PbField>, number: Int): Long? =
        fields.firstOrNull { it.number == number && it.wire == 0 }?.num

    fun bool(fields: List<PbField>, number: Int): Boolean? = long(fields, number)?.let { it != 0L }

    fun str(fields: List<PbField>, number: Int): String? =
        fields.firstOrNull { it.number == number && it.wire == 2 }?.data?.toString(Charsets.UTF_8)

    fun bytes(fields: List<PbField>, number: Int): ByteArray? =
        fields.firstOrNull { it.number == number && it.wire == 2 }?.data

    fun all(fields: List<PbField>, number: Int): List<PbField> = fields.filter { it.number == number }
}
