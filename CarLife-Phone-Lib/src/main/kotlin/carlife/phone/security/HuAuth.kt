package carlife.phone.security

import carlife.phone.protocol.DeviceInfo
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

/**
 * The phone's answer to HU_AUTHEN_REQUEST, as the Baidu CarLife 8.6.7 phone app computes it
 * (`PrivateKeyManager.encryptContentProcess` and `EncryptionUtils.getVerifyCode` in `libencryption.so`).
 *
 * Two variants exist, chosen by the random value the head unit sends:
 * - "2.0;<rnd>" (CarLife 2.0): `md5hex("CARLIFE" + brand + model + sdk + rnd)` in lowercase, where brand, model and
 *   sdk are byte-identical to the fields of the MD_INFO the phone sent ([mdInfoKey]);
 * - anything else: the value after [versionVerify] is RSA-"signed" (RSA/ECB/PKCS1Padding in ENCRYPT_MODE with the
 *   Baidu private key) and sent as Base64 without line breaks.
 *
 * The head unit answers with HU_AUTHEN_RESULT. Most head units also accept a session without the response, but some
 * (Mobis CCNC, VW) verify it. Pure JVM: `java.util.Base64` and `javax.crypto` exist on Android API 26+ and in tests.
 */
object HuAuth {
    private const val ERROR_VERSION = "_00.00.00"
    private const val TRANSFORMATION = "RSA/ECB/PKCS1Padding"

    /** Salt `MD5_HEAD` of `libencryption.so`. */
    private const val V2_SALT = "CARLIFE"

    /** `PRIVATE_KEY` of Baidu's `PrivateKeyManager` (PKCS#8, Base64). */
    private const val PRIVATE_KEY =
    "IMIICdwIBADANBgkqhkiG9w0BAQEFAASCAmEwggJdAgEAAoGBALzoBR3Io5wxQH+IMy0ekUE50s9ZOEPOI/y3bSwXSZEqU0EgDGVRnFBYhr8MSEkv2THTn5HKsUM3gHd3rpQhRG2JrcaFY+iIEJs2iueXvfKd8UqTUFQOZrc7xCz1npg4KResY4VAEN+W19ez/DsKiCS5LaxmwE844xWibTgjspY9AgMBAAECgYA7C/cVcTKaztZPRr5gWw6iKbXYNBYfM58SDi+kuX64TleJor/dJ55JivJLY0ZxAfDM304gXw/7Z6zTKui5ypA9duYu1Pohk/e5UUMFr0+cEyWzTjCJp/XaA/gEhH8g311qeWcALSo6q55vYtTJpc/OUn98nlsr0Mv4XLgaBI2fwQJBAPBw7TkR4Xuvue2tfxh2Fn2x20NJSRjckS7EipfdLSsgZCbwdQ2XL/k6VX01MfQaLQQ6YCF/vrAL1gkXFBuzFpECQQDJIWJGcoM95ms546hHBzu7D0NmEpEh9b9nMEqRmOkzkitxvGApv1VjvZaX6gMrSANADmoz41STGXFea4nviJLtAkEA29v3H4NZMveJxWsrV5vLjx5MG/FMdP5jh2dS7/DgN5pD21NwRYAk7vnHaErVtccluMMEWj1siZ/ejutaiMWm8QJBAIMM+4nHZ3hXwJoRmj3dmq/AMBL8GhC0nShRMOU5awmtPh13jnj1MHAywgLt+W6kF2oPemegG1dVhqbtDw1CQekCQH3xugE28LS6e29233PUBdipwoyRcbDeth70WDS314b17X1WbTXOWF/D28ZZ49NSr1dRhAQwM8VVC/gHdvNpcqA=i"

    val privateKey: PrivateKey by lazy {
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(PRIVATE_KEY)))
    }

    /** The "2.0;<rnd>" variant, with Baidu's exact condition. */
    fun isV2Branch(random: String): Boolean {
        val parts = javaSplit(random, ";")
        return parts.size >= 2 && parts[0] == "2.0" && parts[1].isNotEmpty()
    }

    /**
     * True when Baidu's app sends no response at all: a value without "2.0;" and without "_" makes its
     * `versionVerify` throw (`substring(-1)`). Mobis CCNC sends "1" and expects that silence.
     */
    fun baiduStaysSilent(random: String): Boolean = !isV2Branch(random) && !random.contains('_')

    /** `String.split(regex)` of Java: trailing empty elements are dropped. */
    private fun javaSplit(s: String, sep: String): List<String> {
        val p = s.split(sep)
        return if (p.size == 1) p else p.dropLastWhile { it.isEmpty() }
    }

    /**
     * `PrivateKeyManager.versionVerify` with versionName = [mdVersion]: a suffix after the first "_" that is a newer
     * version than the phone's (or has a different number of parts) is replaced by "_00.00.00". Without "_" Baidu
     * throws; here the string stays as is. Non-numeric parts are skipped (Baidu catches the exception).
     */
    fun versionVerify(str: String, mdVersion: String = DeviceInfo.MD_VERSION): String {
        val idx = str.indexOf('_')
        if (idx < 0) return str
        val suffix = str.substring(idx)
        val stripped = str.replace(suffix, "")
        val theirs = javaSplit(suffix.replace("_", ""), ".")
        val ours = javaSplit(mdVersion, ".")
        if (ours.size != theirs.size) return stripped + ERROR_VERSION
        for (i in ours.indices) {
            val a = theirs[i].toIntOrNull() ?: continue
            val b = ours[i].toIntOrNull() ?: continue
            if (a > b) return stripped + ERROR_VERSION
            if (a < b) return str
        }
        return str
    }

    /**
     * Baidu's `CONNECT_ENCRYPTION_MD_INFO`: brand + model + sdk of the MD_INFO that was sent. The head unit takes it
     * from the same MD_INFO, so the fields must match byte for byte.
     */
    fun mdInfoKey(info: DeviceInfo): String = info.brand + info.model + info.sdk

    /**
     * `getVerifyCode` of `libencryption.so`: md5(MD5_HEAD + str) as lowercase hex. Baidu's APK signature check
     * (`APP_SIGNATURE_CARLIFE`) is skipped: with a foreign signature it simply returns null. The head unit compares
     * the same md5 with strcmp.
     */
    fun verifyCode(str: String): String {
        val d = MessageDigest.getInstance("MD5").digest((V2_SALT + str).toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** encryptValue of MD_AUTHEN_RESPONSE for the head unit's [random] value. */
    fun encryptValue(random: String, mdInfoKey: String = ""): String {
        if (isV2Branch(random)) return verifyCode(mdInfoKey + javaSplit(random, ";")[1])
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        val sig = cipher.doFinal(versionVerify(random).toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(sig)
    }
}
