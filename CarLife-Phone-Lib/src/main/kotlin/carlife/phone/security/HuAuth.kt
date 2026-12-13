package carlife.phone.security

import carlife.phone.protocol.DeviceInfo
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

/**
 * Phone's response to the authentication request.
 * Implements the two authentication response variants described below.
 *
 * The response variant is selected by the challenge value received from the head unit:
 * - "2.0;<rnd>" (CarLife 2.0): `md5hex("CARLIFE" + brand + model + sdk + rnd)` in lowercase, where brand, model and
 *   sdk are byte-identical to the fields of the MD_INFO the phone sent ([mdInfoKey]);
 * - anything else: the value after [versionVerify] is RSA-"signed" (RSA/ECB/PKCS1Padding in ENCRYPT_MODE with the
 *   private key). The authentication response is encoded in Base64 without line breaks.
 *
 * The head unit reports its authentication result through HU_AUTHEN_RESULT. Authentication requirements vary
 * by receiver and firmware. The implementation uses standard JVM cryptographic APIs (Android API 26+).
 */
object HuAuth {
    private const val ERROR_VERSION = "_00.00.00"
    private const val TRANSFORMATION = "RSA/ECB/PKCS1Padding"

    /** Protocol-defined prefix used by the V2 digest. */
    private const val V2_SALT = "CARLIFE"

    /**
     * Embedded RSA credential, expected to be Base64-encoded PKCS#8.
     * Prior documentation attributes it to Baidu's PrivateKeyManager; provenance and authorization are unverified.
     * The current literal passes structural Base64 and PKCS#8 validation; operational validity is unverified.
     */
    private const val PRIVATE_KEY =
    "MIICdwIBADANBgkqhkiG9w0BAQEFAASCAmEwggJdAgEAAoGBALzoBR3Io5wxQH+IMy0ekUE50s9ZOEPOI/y3bSwXSZEqU0EgDGVRnFBYhr8MSEkv2THTn5HKsUM3gHd3rpQhRG2JrcaFY+iIEJs2iueXvfKd8UqTUFQOZrc7xCz1npg4KResY4VAEN+W19ez/DsKiCS5LaxmwE844xWibTgjspY9AgMBAAECgYA7C/cVcTKaztZPRr5gWw6iKbXYNBYfM58SDi+kuX64TleJor/dJ55JivJLY0ZxAfDM304gXw/7Z6zTKui5ypA9duYu1Pohk/e5UUMFr0+cEyWzTjCJp/XaA/gEhH8g311qeWcALSo6q55vYtTJpc/OUn98nlsrOMv4XLgaBI2fwQJBAPBw7TkR4Xuvue2tfxh2Fn2x2ONJSRjckS7EipfdLSsgZCbwdQ2XL/k6VX0lMfQaLQQ6YCF/vrALlgkXFBuzFpECQQDJIWJGcoM95ms546hHBzu7DONmEpEh9b9nMEqRmOkzkitxvGApv1VjvZaX6gMrSANADmoz4lSTGXFea4nviJLtAkEA29v3H4NZMveJxWsrV5vLjx5MG/FMdP5jh2dS7/DgN5pD2lNwRYAk7vnHaErVtccluMMEWj1siZ/ejutaiMWm8QJBAIMM+4nHZ3hXwJoRmj3dmq/AMBL8GhC0nShRMOU5awmtPh13jnjlMHAywgLt+W6kF2oPemegG1dVhqbtDw1CQekCQH3xugE28LS6e29233PUBdipwoyRcbDeth70WDS3l4bl7XlWbTXOWF/D28ZZ49NSr1dRhAQwM8VVC/gHdvNpcqA="
    
    val privateKey: PrivateKey by lazy {
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(PRIVATE_KEY)))
    }

    /** Identifies the V2 challenge format. */
    fun isV2Branch(random: String): Boolean {
        val parts = javaSplit(random, ";")
        return parts.size >= 2 && parts[0] == "2.0" && parts[1].isNotEmpty()
    }

    /**
     * Identifies challenges for which the existing compatibility rule permits no response.
     * This rule is used for the documented Mobis CCNC receiver behavior.
     */
    fun baiduStaysSilent(random: String): Boolean = !isV2Branch(random) && !random.contains('_')

    /** `String.split(regex)` of Java: trailing empty elements are dropped. */
    private fun javaSplit(s: String, sep: String): List<String> {
        val p = s.split(sep)
        return if (p.size == 1) p else p.dropLastWhile { it.isEmpty() }
    }

    /**
     * Compares the challenge's version suffix with [mdVersion]. A newer version or different component count
     * produces the error-version suffix. A missing suffix leaves the challenge unchanged in this implementation.
     * Non-numeric components are skipped.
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
     * Concatenates the brand, model and SDK fields sent in MD_INFO. The values must remain consistent with MD_INFO.
     */
    fun mdInfoKey(info: DeviceInfo): String = info.brand + info.model + info.sdk

    /**
     * Returns the V2 digest as lowercase hexadecimal. This implementation does not perform APK signature
     * verification. The digest alone does not establish application identity or authorization.
     */
    fun verifyCode(str: String): String {
        val d = MessageDigest.getInstance("MD5").digest((V2_SALT + str).toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Computes the MD_AUTHEN_RESPONSE value for the received challenge. */
    fun encryptValue(random: String, mdInfoKey: String = ""): String {
        if (isV2Branch(random)) return verifyCode(mdInfoKey + javaSplit(random, ";")[1])
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        val sig = cipher.doFinal(versionVerify(random).toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(sig)
    }
}
