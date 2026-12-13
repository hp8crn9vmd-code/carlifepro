import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.TransportKind
import java.util.concurrent.atomic.AtomicLong

private fun msg(body: ByteArray, type: Int = MsgType.HU_PROTOCOL_VERSION, truncated: Boolean = false) =
    CmdMsg(type, 0, body.size, body, truncated)
fun main() {
    val versions = listOf(1 to 0, 2 to 0, 2 to 1, 3 to 1, 3 to 2, 4 to 0)
    var count = 0
    for ((major, minor) in versions) for (screen in listOf(false, true)) {
        var reads = 0
        val h = ProtocolHandshake({ screen }) { reads++; DeviceInfo(brand="QA", model="fixture", sdk="29", sdkInt=29) }
        val good = msg(Msgs.protocolVersion(major, minor))
        val invalid = listOf(
            msg(ByteArray(0)), msg(PbWriter().int32(1, major).toByteArray()),
            msg(PbWriter().int32(2, minor).toByteArray()),
            msg(Msgs.protocolVersion(0, minor)), msg(Msgs.protocolVersion(major, -1)),
            msg(PbWriter().int32(1, major).int32(1, major).int32(2, minor).toByteArray()),
            msg(PbWriter().string(1, "2").int32(2, minor).toByteArray()),
            msg(good.body, truncated=true), msg(good.body, type=MsgType.VIDEO_ENCODER_INIT)
        )
        invalid.forEach { check(h.accept(it) == null) }
        check(reads == 0 && h.major == 0)
        val first = h.accept(good)!!
        check(!first.repeated && first.major == major && first.minor == minor)
        val expected = mutableListOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND)
        if (screen) expected.add(MsgType.SCREEN_ON)
        expected.add(MsgType.MD_INFO)
        check(first.commands.map { it.type } == expected)
        repeat(3) {
            val again = h.accept(good)!!
            check(again.repeated && again.mdInfoKey == first.mdInfoKey)
            check(again.commands.zip(first.commands).all { (a,b) -> Wire.cmdInner(a.type,a.body).contentEquals(Wire.cmdInner(b.type,b.body)) })
        }
        invalid.forEach { check(h.accept(it) == null) }
        check(h.accept(msg(Msgs.protocolVersion(major,minor+1))) == null)
        check(reads == 1 && h.major == major && h.minor == minor)
        val fields = PbReader.parse(Handshake.moduleStatus(major).body!!)!!
        check(PbReader.int(fields,1) == if (major >= 2) 7 else 5)
        count++
    }
    println("QA-07 CarLife: $count version/screen matrices, invalid, duplicate and changed greetings passed")
    val unknown = ProtocolHandshake({false}) { DeviceInfo() }.accept(msg(Msgs.protocolVersion(999,0)))
    println("QA-07 CarLife: unverified future version is syntactically accepted=" + (unknown != null) + "; no interoperability claim")
    var gaps = 0
    for (kind in listOf(TransportKind.USB_AOA, TransportKind.WIFI_TCP6)) {
        val now = AtomicLong(0)
        val t = FakeTransport(kind)
        val listener = RecordingListener()
        val s = CarLifeSession(t, SessionConfig(DeviceInfo(),contentEncryption=false),listener,clock={now.get()})
        try {
            s.start()
            now.set(10000)
            Thread.sleep(1300)
            check(!s.isConnected && !s.isVideoActive)
            if (!s.isClosed) {
                gaps++
                println("QA-07 RAW OBSERVATION: " + kind.name + " silent greeting at 10s has no automatic session deadline")
            }
        } finally { s.close("QA-07 fixture cleanup") }
        check(t.closed)
    }
    check(gaps == 2) { "Raw engine timeout ownership changed; review SDK lifecycle contract" }
    println("QA-07 raw engine observation: lifecycle deadline is caller-owned; SDK deadline tests are mandatory")
}
