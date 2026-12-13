import carlife.phone.protocol.*

private fun hex(s: String) = s.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun same(label: String, actual: ByteArray, expected: String) {
    check(actual.contentEquals(hex(expected))) { label }
}
private inline fun rejected(block: () -> Unit) {
    var rejected = false
    try { block() } catch (_: IllegalArgumentException) { rejected = true }
    check(rejected) { "expected rejection" }
}

fun main() {
    // Literal synthetic golden vectors, independent of the runtime serializer.
    same("outer big endian", Wire.outerHeader(1, 10), "000000010000000a")
    same("command", Wire.cmdInner(0x00010001, hex("0802")), "00020000000100010802")
    same("touch", Wire.cmdInner(0x00068002, hex("080110021803")), "0006000000068002080110021803")
    same("video timestamp", Wire.dataInner(0x00020001, 0x89abcdef.toInt(), hex("010203")), "0000000389abcdef00020001010203")
    same("empty data", Wire.dataInner(0x00030006, -1, null), "00000000ffffffff00030006")
    val cmd = Wire.parseCmd(hex("000212340001ffffaabb"))!!
    check(cmd.type == 0x0001ffff && cmd.reserved == 0x1234 && cmd.declaredLength == 2 && !cmd.truncated)
    same("unknown message body", cmd.body, "aabb")
    check(Wire.parseCmd(hex("0003000000010001aa"))!!.truncated)
    check(Wire.parseCmd(ByteArray(7)) == null)
    val data = Wire.parseData(hex("0000000389abcdef00020001010203"))!!
    check(data.type == 0x00020001 && data.timestamp == 0x89abcdef.toInt() && data.declaredLength == 3 && !data.truncated)
    check(Wire.parseData(hex("ffffffff0000000000020001aa"))!!.truncated)
    check(Wire.parseData(ByteArray(11)) == null)
    val largest = ByteArray(65535) { it.toByte() }
    val max = Wire.cmdInner(0x10001, largest)
    check(Wire.parseCmd(max)!!.body.contentEquals(largest))
    rejected { Wire.cmdInner(0x10001, ByteArray(65536)) }
    same("version", Msgs.protocolVersion(2, 0), "08021000")
    same("match", Msgs.matchStatus(1), "0801")
    same("display", Msgs.videoEncoderInfo(1280, 720, 30), "08800a10d005181e")
    same("fps", Msgs.frameRate(60), "083c")
    same("synthetic auth result", Msgs.authenResult(false), "0800")
    same("touch", Msgs.touchAction(2, 128, 255, 0, 1), "080210800118ff0120002801")
    same("audio", Msgs.audioInit(48000, 2, 16), "0880f70210021810")
    same("module", Msgs.moduleStatusSingle(3, 1), "0801120408031001")
    same("negative", PbWriter().int32(1, -1).toByteArray(), "08ffffffffffffffffff01")
    same("UTF8", PbWriter().string(1, "é").toByteArray(), "0a02c3a9")
    val fields = PbReader.parse(hex("0802a00696010d785634121108070605040302011a02aabb"))!!
    check(PbReader.int(fields, 1) == 2 && PbReader.long(fields, 100) == 150L)
    check(fields[2].wire == 5 && fields[2].num == 0x12345678L)
    check(fields[3].wire == 1 && fields[3].num == 0x0102030405060708L)
    same("length-delimited", PbReader.bytes(fields, 3)!!, "aabb")
    check(PbReader.parse(hex("0a03aa")) == null && PbReader.parse(hex("0b")) == null)
    println("QA-05 CarLife: golden headers, protobuf, unknown fields, limits and timestamps passed")
    var count = 0
    for (channel in 1..6) for (length in listOf(0, 1, 127, 128, 1024, 16384)) {
        val body = ByteArray(length) { (it * 31 + channel).toByte() }
        val type = (channel shl 16) or 0x8001
        val inner = if (Channel.isCmdStyle(channel)) Wire.cmdInner(type, body) else Wire.dataInner(type, -123, body)
        if (Channel.isCmdStyle(channel)) {
            val parsed = Wire.parseCmd(inner)!!
            check(parsed.type == type && parsed.body.contentEquals(body) && !parsed.truncated)
        } else {
            val parsed = Wire.parseData(inner)!!
            check(parsed.type == type && parsed.timestamp == -123 && parsed.data.contentEquals(body) && !parsed.truncated)
        }
        val pieces = Wire.writeSequence(channel, inner)
        check(pieces[0].size == 8 && pieces.drop(1).all { it.size <= Wire.CHUNK })
        val stream = pieces.fold(ByteArray(0)) { a, b -> a + b }
        for (chunk in listOf(1, 7, 257, 16384)) {
            val parser = FrameParser()
            var emitted = 0
            var off = 0
            while (off < stream.size) {
                val n = minOf(chunk, stream.size - off)
                parser.feed(stream, off, n) { c, b ->
                    check(c == channel && b.contentEquals(inner))
                    emitted++
                }
                off += n
            }
            check(emitted == 1 && parser.pending() == 0)
            count++
        }
    }
    println("QA-05 CarLife: $count round-trip/fragmentation cases passed")
    println("QA-05 PASS")
}
