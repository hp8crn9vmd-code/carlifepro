/*
 * Copyright 2026 OneAboveAll1964 (https://github.com/OneAboveAll1964).
 * Licensed under the Apache License, Version 2.0. See NOTICE and licenses/FT-LICENSE.txt.
 * Adapted from FT revision 9a01b9e (via Bridge).
 */
package carlife.phone.security

import carlife.phone.protocol.CmdMsg
import carlife.phone.protocol.Wire
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Baidu CarLife's optional session content encryption.
 *
 * 1. Phone -> MD_RSA_PUBLIC_KEY_REQUEST (empty).
 * 2. Head unit -> HU_RSA_PUBLIC_KEY_RESPONSE {field 1: Base64 X.509 RSA public key}.
 * 3. [aesKeyRequest] creates a 16-character alphanumeric ASCII AES-128 key and wraps it with that key
 *    (RSA/ECB/PKCS1Padding, Base64); the phone sends it in MD_AES_KEY_SEND_REQUEST and [armIncoming] enables
 *    decryption of inbound bodies, because the head unit switches on encryption as soon as it has the key.
 * 4. Head unit -> HU_AES_REC_RESPONSE; [enableOutgoing] sends MD_ENCRYPT_READY and encrypts outbound bodies from then on.
 *
 * Bodies are AES/ECB/PKCS5Padding (Android's default "AES"); headers stay in clear text and their length field is the
 * ciphertext length. An inbound body that does not decrypt is taken as plain text: late handshake replies can still
 * be unencrypted.
 */
class ContentCrypto(private val log: (String) -> Unit = {}) {
    private val requested = AtomicBoolean()

    @Volatile private var key: SecretKeySpec? = null
    @Volatile private var incoming = false
    @Volatile private var outgoing = false
    private var decryptFailureLogged = false

    /** Outbound encryption is active. */
    val active: Boolean get() = outgoing
    val hasPendingKey: Boolean get() = key != null
    val negotiating: Boolean get() = requested.get()

    /** True once per session: the caller then sends MD_RSA_PUBLIC_KEY_REQUEST. */
    fun beginNegotiation(): Boolean = requested.compareAndSet(false, true)

    /** Clears all key material and state for a new or reset session. */
    @Synchronized
    fun reset() {
        requested.set(false)
        key = null
        incoming = false
        outgoing = false
        decryptFailureLogged = false
    }

    /**
     * Creates a fresh AES key, keeps it as the pending session key and returns the Base64 RSA-wrapped key for
     * MD_AES_KEY_SEND_REQUEST, or null when the head unit's public key is invalid.
     */
    @Synchronized
    fun aesKeyRequest(rsaPublicKeyBase64: String): String? {
        key = null
        incoming = false
        outgoing = false
        decryptFailureLogged = false
        return runCatching {
            val spki = Base64.getDecoder().decode(rsaPublicKeyBase64.filterNot(Char::isWhitespace))
            val pub = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spki))
            val rnd = SecureRandom()
            // Baidu CarLife uses a 16-character alphanumeric ASCII string as the raw 128-bit AES key.
            val k = String(CharArray(16) { ALPHABET[rnd.nextInt(ALPHABET.length)] })
            val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            c.init(Cipher.ENCRYPT_MODE, pub)
            val wrapped = c.doFinal(k.toByteArray(Charsets.UTF_8))
            val request = Base64.getEncoder().encodeToString(wrapped)
            key = SecretKeySpec(k.toByteArray(Charsets.UTF_8), "AES")
            request
        }.getOrNull()
    }

    /** Enables decryption of inbound bodies once the wrapped key has been sent. */
    @Synchronized
    fun armIncoming() {
        incoming = true
    }

    /**
     * Activates outbound encryption after HU_AES_REC_RESPONSE. [sendReady] (MD_ENCRYPT_READY) is called first and
     * still goes out in clear text. False when no key is pending, inbound is not armed, or outbound is already active.
     */
    @Synchronized
    fun enableOutgoing(sendReady: () -> Unit): Boolean {
        if (key == null || !incoming || outgoing) return false
        sendReady()
        outgoing = true
        return true
    }

    /** Inner CMD/TOUCH message with an encrypted body. */
    fun command(type: Int, body: ByteArray?): ByteArray = Wire.cmdInner(type, encryptOut(body))

    /** Parses an inbound CMD/TOUCH message and decrypts its body when inbound decryption is armed. */
    fun decodeCommand(inner: ByteArray): CmdMsg? {
        val frame = Wire.parseCmd(inner) ?: return null
        if (frame.truncated) return frame
        return CmdMsg(frame.type, frame.reserved, frame.declaredLength, decryptIn(frame.body), false)
    }

    /** Inner data message; the body is encrypted when [encrypt] and outbound encryption is active. */
    fun stream(type: Int, time: Int, body: ByteArray, encrypt: Boolean): ByteArray =
        Wire.dataInner(type, time, if (encrypt) encryptOut(body) else body)

    fun encryptOut(payload: ByteArray?): ByteArray? {
        if (payload == null || payload.isEmpty()) return payload
        val k = synchronized(this) { if (outgoing) key else null } ?: return payload
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.ENCRYPT_MODE, k)
        return cipher.doFinal(payload)
    }

    fun decryptIn(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return payload
        val k = synchronized(this) { if (incoming) key else null } ?: return payload
        return try {
            val c = Cipher.getInstance(AES)
            c.init(Cipher.DECRYPT_MODE, k)
            c.doFinal(payload)
        } catch (e: GeneralSecurityException) {
            // Reported once per key, so a wrong key is visible without flooding the log.
            val report = synchronized(this) {
                if (key !== k || decryptFailureLogged) false else {
                    decryptFailureLogged = true
                    true
                }
            }
            if (report) log("AES: inbound body did not decrypt, using it as plain text (${payload.size} bytes, ${e.javaClass.simpleName})")
            payload
        }
    }

    companion object {
        private const val AES = "AES/ECB/PKCS5Padding"
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        /** Largest plaintext whose ciphertext still fits [limit] bytes (PKCS#5 always adds 1..16 bytes). */
        fun maxPlaintextFor(limit: Int): Int = limit / 16 * 16 - 1
    }
}
