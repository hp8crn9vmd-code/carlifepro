import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.security.HuAuth
import carlife.phone.transport.TransportKind
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

fun main() {
    // Pure digest and identity-field construction only; never call encryptValue,
    // HU_AUTHEN_REQUEST, the embedded credential or any vendor signing operation.
    val synthetic=listOf(
        DeviceInfo(brand="fixture-A",model="model-1",sdk="35",sdkInt=35),
        DeviceInfo(brand="fixture-B",model="model-2",sdk="35",sdkInt=35),
        DeviceInfo(brand="fixture-C",model="model-3",sdk="36",sdkInt=36))
    var count=0
    for(info in synthetic) for(challenge in listOf("test-0001","test-0002","test-0003","test-0004")){
        val identity=info.brand+info.model+info.sdk
        check(HuAuth.mdInfoKey(info)==identity)
        val digest=MessageDigest.getInstance("MD5").digest(("CARLIFE"+identity+challenge).toByteArray(Charsets.UTF_8))
            .joinToString(""){"%02x".format(it.toInt() and 255)}
        check(HuAuth.verifyCode(identity+challenge)==digest)
        count++
    }
    println("QA-08 supplement: $count/12 synthetic identity-field and independent digest comparisons passed")
    // Observations of status-notification semantics only, no challenge or signing.
    // A status callback is not an authentication decision or proof of peer identity.
    var observations=0
    for(kind in TransportKind.entries){
        val clock=AtomicLong(0)
        val transport=FakeTransport(kind)
        val listener=RecordingListener()
        val session=CarLifeSession(transport,SessionConfig(synthetic[0],contentEncryption=false),listener,clock={clock.get()})
        try {
            session.start()
            transport.cmd(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0))
            val status=byteArrayOf(8,1)
            transport.cmd(MsgType.HU_AUTHEN_RESULT,status)
            check(listener.count("auth true")==1)
            transport.cmd(MsgType.HU_AUTHEN_RESULT,status)
            check(listener.count("auth true")==2)
            observations++
            clock.set(300000)
            transport.cmd(MsgType.HU_AUTHEN_RESULT,status)
            check(listener.count("auth true")==3)
            observations++
            check(!session.isVideoActive)
        } finally { session.close() }
        check(transport.closed)
        val next=FakeTransport(kind)
        val other=RecordingListener()
        val second=CarLifeSession(next,SessionConfig(synthetic[1],contentEncryption=false),other)
        try {
            second.start()
            next.cmd(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0))
            next.cmd(MsgType.HU_AUTHEN_RESULT,byteArrayOf(8,1))
            check(other.count("auth true")==1 && !second.isVideoActive)
            observations++
        } finally { second.close() }
        check(next.closed)
    }
    println("QA-08 supplement: $observations/9 status-notification observations reproduced across three transports")
    println("QA-08 LIMITATION: repeated, delayed and new-session status notifications are forwarded; callbacks do not establish fresh authenticated identity")
    println("QA-08 BLOCKED: proof acceptance, expiry, replay prevention and identity substitution resistance require authorized protocol-compatible verification; no credential-dependent operations executed")
}
