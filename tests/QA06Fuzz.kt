import carlife.phone.protocol.*
import java.util.Random

private val random = Random(20261213L)
private fun bytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }
private fun expect(condition: Boolean, label: String) { check(condition) { label } }
fun main() {
    // Explicit regression: maximum positive length, valid empty field, and a truncated field.
    val malformed = byteArrayOf(10) + ByteArray(8) { 0xff.toByte() } + byteArrayOf(0x7f)
    check(PbReader.parse(malformed) == null) { "CLP-QA06-01 length overflow" }
    check(PbReader.parse(byteArrayOf(10, 0))!!.single().data!!.isEmpty())
    check(PbReader.parse(byteArrayOf(10, 2, 1)) == null)
    println("CLP-QA06-01 direct regression passed")
    val counts = IntArray(5)
    val failures = mutableListOf<String>()
    var failed = 0
    for (i in 0 until 100000) {
        val group = i % 5
        try {
            when (group) {
                0 -> {
                    val channel = 1 + random.nextInt(6)
                    val type = (channel shl 16) or random.nextInt(65536)
                    val data = bytes(random.nextInt(513))
                    val time = random.nextInt()
                    if (Channel.isCmdStyle(channel)) {
                        val result = Wire.parseCmd(Wire.cmdInner(type, data))!!
                        expect(result.type == type && result.body.contentEquals(data) && !result.truncated, "cmd round-trip")
                    } else {
                        val result = Wire.parseData(Wire.dataInner(type, time, data))!!
                        expect(result.type == type && result.timestamp == time && result.data.contentEquals(data) && !result.truncated, "data round-trip")
                    }
                }
                1 -> {
                    val raw = bytes(random.nextInt(257))
                    Wire.parseCmd(raw)?.let { expect(it.body.size <= raw.size - 8, "cmd payload bound") }
                    Wire.parseData(raw)?.let { expect(it.data.size <= raw.size - 12, "data payload bound") }
                }
                2 -> {
                    val value = random.nextLong()
                    val data = bytes(random.nextInt(65))
                    val raw = PbWriter().int64(1, value).bytes(2, data).toByteArray()
                    val parsed = PbReader.parse(raw)!!
                    expect(PbReader.long(parsed, 1) == value && PbReader.bytes(parsed, 2)!!.contentEquals(data), "protobuf round-trip")
                }
                3 -> {
                    val raw = if (i % 20 == 3) {
                        // Independently crafted length-delimited field with extreme positive varint length.
                        byteArrayOf(10) + ByteArray(8) { 0xff.toByte() } + byteArrayOf(0x7f)
                    } else bytes(random.nextInt(257))
                    PbReader.parse(raw)?.forEach { f -> expect((f.data?.size ?: 0) <= raw.size, "protobuf payload bound") }
                }
                4 -> {
                    val parser = FrameParser()
                    val raw = bytes(random.nextInt(513))
                    if (i % 10 == 4) {
                        val channel = 1 + random.nextInt(6)
                        val type = (channel shl 16) or 1
                        val inner = if (Channel.isCmdStyle(channel)) Wire.cmdInner(type, raw) else Wire.dataInner(type, i, raw)
                        val stream = Wire.outerHeader(channel, inner.size) + inner
                        var off = 0
                        var seen = 0
                        while (off < stream.size) {
                            val n = minOf(stream.size - off, 1 + random.nextInt(31))
                            parser.feed(stream, off, n) { c, b -> expect(c == channel && b.contentEquals(inner), "frame round-trip"); seen++ }
                            off += n
                        }
                        expect(seen == 1 && parser.pending() == 0, "frame completion")
                    } else {
                        parser.feed(raw, 0, raw.size) { _, b -> expect(b.size <= raw.size, "frame allocation bound") }
                        expect(parser.pending() in 0..raw.size, "frame buffer bound")
                    }
                }
            }
            counts[group]++
        } catch (e: Exception) {
            failed++
            if (failures.size < 10) failures.add("case=$i group=$group exception=" + e.javaClass.simpleName)
        }
    }
    println("QA-06 seed=20261213 attempted=100000 passed=" + counts.sum() + " failed=$failed")
    println("QA-06 groups: valid wire, malformed wire, valid protobuf, malformed protobuf, incremental frames: " + counts.joinToString())
    failures.forEach(::println)
    check(failed == 0 && counts.all { it == 20000 }) { "QA-06 gate failed; see case indices" }
    println("QA-06 PASS")
}
