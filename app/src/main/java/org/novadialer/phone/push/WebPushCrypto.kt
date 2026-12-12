package org.novadialer.phone.push

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The receiving side of encrypted Web Push (RFC 8291, `aes128gcm` content coding from RFC 8188),
 * with standard java.security / javax.crypto only: P-256 ECDH, HKDF-SHA256 and AES-128-GCM.
 */
object WebPushCrypto {

    /** This device's subscription keys: the P-256 key pair and the 16-byte auth secret. */
    class Keys(val privateKeyPkcs8: ByteArray, val publicKey: ByteArray, val authSecret: ByteArray) {
        /** `p256dh`: the uncompressed public point, base64url without padding. */
        val p256dh: String get() = b64(publicKey)
        val auth: String get() = b64(authSecret)
    }

    private val random = SecureRandom()

    fun generateKeys(): Keys {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), random)
        val pair = gen.generateKeyPair()
        val secret = ByteArray(16).also { random.nextBytes(it) }
        return Keys(pair.private.encoded, uncompressed(pair.public as ECPublicKey), secret)
    }

    /** The subscription to give the push sender: `{"endpoint":…,"keys":{"p256dh":…,"auth":…}}`. */
    fun subscriptionJson(endpoint: String, keys: Keys): String =
        "{\"endpoint\":\"${jsonEscape(endpoint)}\",\"keys\":{\"p256dh\":\"${keys.p256dh}\",\"auth\":\"${keys.auth}\"}}"

    /** Decrypts one `aes128gcm` message body; null when it is not one or was not made for these keys. */
    fun decrypt(body: ByteArray, keys: Keys): ByteArray? = runCatching { decryptOrThrow(body, keys) }.getOrNull()

    private fun decryptOrThrow(body: ByteArray, keys: Keys): ByteArray {
        // Header: salt (16), record size (4), key id length (1), key id = the sender's public key.
        require(body.size > 21)
        val salt = body.copyOfRange(0, 16)
        val recordSize = ByteBuffer.wrap(body, 16, 4).int
        val idLen = body[20].toInt() and 0xFF
        require(idLen == 65 && body.size > 21 + idLen + 16)
        val senderPublic = body.copyOfRange(21, 21 + idLen)
        val record = body.copyOfRange(21 + idLen, body.size)
        // One record only: a push message is at most 4 KiB.
        require(recordSize >= record.size)

        val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keys.privateKeyPkcs8))
        val shared = ecdh(privateKey, senderPublic)

        val keyInfo = "WebPush: info\u0000".toByteArray() + keys.publicKey + senderPublic
        val ikm = hkdf(keys.authSecret, shared, keyInfo, 32)
        val cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\u0000".toByteArray(), 16)
        val nonce = hkdf(salt, ikm, "Content-Encoding: nonce\u0000".toByteArray(), 12)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
        val padded = cipher.doFinal(record)
        // The last record ends with the delimiter 0x02, then zero or more 0x00 of padding.
        val end = padded.indexOfLast { it != 0.toByte() }
        require(end >= 0 && padded[end] == 2.toByte())
        return padded.copyOfRange(0, end)
    }

    private fun ecdh(privateKey: PrivateKey, peerUncompressed: ByteArray): ByteArray {
        require(peerUncompressed[0] == 4.toByte())
        val x = BigInteger(1, peerUncompressed.copyOfRange(1, 33))
        val y = BigInteger(1, peerUncompressed.copyOfRange(33, 65))
        val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256()))
        return KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(peer, true)
            generateSecret()
        }
    }

    /** HKDF-SHA256 (RFC 5869) with one expand block, enough for every length used here. */
    private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(prk, info + byteArrayOf(1)).copyOf(length)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    private fun p256(): ECParameterSpec =
        AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }

    private fun uncompressed(key: ECPublicKey): ByteArray =
        byteArrayOf(4) + unsigned32(key.w.affineX) + unsigned32(key.w.affineY)

    private fun unsigned32(n: BigInteger): ByteArray {
        val raw = n.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun unb64(text: String): ByteArray = Base64.getUrlDecoder().decode(text.trim().trimEnd('='))

    private fun jsonEscape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
