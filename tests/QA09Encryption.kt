import carlife.phone.security.ContentCrypto
import carlife.phone.protocol.*
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

fun main() {
    val peer = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val publicKey=Base64.getEncoder().encodeToString(peer.public.encoded)
    val crypto=ContentCrypto()
    check(crypto.beginNegotiation() && !crypto.beginNegotiation())
    check(!crypto.enableOutgoing { error("premature ready") })
    for (bad in listOf("", "not base64!", Base64.getEncoder().encodeToString(ByteArray(32)))) {
        check(crypto.aesKeyRequest(bad)==null && !crypto.hasPendingKey)
    }
    val rsa=Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE,peer.private) }
    val key=rsa.doFinal(Base64.getDecoder().decode(crypto.aesKeyRequest(publicKey)!!))
    try {
        check(key.size==16 && key.all { it.toInt() in 48..57 || it.toInt() in 65..90 || it.toInt() in 97..122 })
        val secret=SecretKeySpec(key,"AES")
        fun peerCipher(mode:Int)=Cipher.getInstance("AES/ECB/PKCS5Padding").apply { init(mode,secret) }
        check(!crypto.enableOutgoing { error("unarmed") })
        crypto.armIncoming()
        check(crypto.enableOutgoing { check(!crypto.active) })
        check(!crypto.enableOutgoing { error("duplicate") })
        val random=Random(20261213)
        val lengths=listOf(0,1,15,16,17,31,32,33,255,256,257,1024,14991,16384)
        var count=0
        for (size in lengths) repeat(8) {
            val plain=random.nextBytes(size)
            val expected=if(size==0) plain else peerCipher(Cipher.ENCRYPT_MODE).doFinal(plain)
            check(crypto.encryptOut(plain)!!.contentEquals(expected))
            check(crypto.decryptIn(expected).contentEquals(plain))
            val cmd=Wire.parseCmd(crypto.command(MsgType.HU_PROTOCOL_VERSION,plain))!!
            check(cmd.body.contentEquals(expected) && cmd.declaredLength==expected.size)
            val data=Wire.parseData(crypto.stream(MsgType.VIDEO_DATA,123,plain,true))!!
            check(data.timestamp==123 && data.data.contentEquals(expected))
            check(Wire.parseData(crypto.stream(MsgType.MEDIA_INIT,123,plain,false))!!.data.contentEquals(plain))
            count++
        }
        println("QA-09 CarLife: $count/112 independent JCA agreement, body/header and round-trip cases passed")
        // Document legacy behavior with non-sensitive synthetic data; not a security guarantee.
        val malformed=ByteArray(15)
        check(crypto.decryptIn(malformed).contentEquals(malformed))
        val repeated=crypto.encryptOut(ByteArray(32){7})!!
        check(repeated.copyOfRange(0,16).contentEquals(repeated.copyOfRange(16,32)))
        check(crypto.decryptIn(repeated).contentEquals(crypto.decryptIn(repeated)))
        println("QA-09 LIMITATION: legacy ECB exposes repeated blocks; non-decryptable bodies fall back to plaintext; no authenticated integrity or replay protection implied")
        crypto.reset()
        check(!crypto.active && !crypto.hasPendingKey && !crypto.negotiating)
        check(crypto.encryptOut(byteArrayOf(1))!!.contentEquals(byteArrayOf(1)))
    } finally { key.fill(0); crypto.reset() }
    println("QA-09 PASS: documented legacy encryption behavior only")
}
