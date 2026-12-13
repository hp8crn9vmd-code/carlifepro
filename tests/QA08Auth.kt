import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.TransportKind

fun main() {
    val cases = listOf(
        byteArrayOf(8,1) to "auth true",
        byteArrayOf(8,0) to "auth false",
        ByteArray(0) to "auth null",
        byteArrayOf(8,0x80.toByte()) to "auth null",
        byteArrayOf(10,2,1) to "auth null"
    )
    var count = 0
    for (kind in TransportKind.entries) for ((body,expected) in cases) {
        val t=FakeTransport(kind)
        val l=RecordingListener()
        val s=CarLifeSession(t,SessionConfig(DeviceInfo(),contentEncryption=false),l)
        try {
            s.start()
            t.cmd(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0))
            t.cmd(MsgType.HU_AUTHEN_RESULT,body)
            l.await(expected)
            check(l.count(expected)==1)
            count++
        } finally { s.close("fixture cleanup") }
        check(t.closed)
    }
    println("QA-08 CarLife: $count synthetic result dispatch cases passed")
    println("QA-08 CarLife: true result is a peer assertion, not proof of identity")
    println("QA-08 CarLife: credential-dependent proof, expiry, replay and substitution not verified; BLOCKED")
}
