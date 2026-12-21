package org.evensteven.phone.simcap.adb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * ADB Wireless-debugging pairing wire protocol (clean-room from AOSP
 * packages/modules/adb pairing_connection.cpp, pairing_auth.cpp,
 * aes_128_gcm.cpp, proto/pairing.proto; Apache-2.0 sources, read as spec).
 *
 * Layer: TLS 1.3 (client cert = our adb key cert, peer cert not verified) ->
 * PairingPacket{version=1,type,payload BE u32} frames:
 *   SPAKE2_MSG(0) both ways, then PEER_INFO(1) both ways encrypted with
 *   AES-128-GCM (key = HKDF-SHA256(spake key, info "adb pairing_auth aes-128-gcm key"),
 *   nonce = 8-byte LE message counter zero padded to 12, no AAD).
 * SPAKE2 password = pairing code bytes || TLS exported keying material
 * (label "adb-label\0", length 64, no context).
 */
object PairingProtocol {
    const val VERSION = 1
    const val TYPE_SPAKE2_MSG = 0
    const val TYPE_PEER_INFO = 1
    const val MAX_PEER_INFO_SIZE = 8192
    const val MAX_PAYLOAD = MAX_PEER_INFO_SIZE * 2
    const val PEER_TYPE_RSA_PUB_KEY = 0
    const val PEER_TYPE_DEVICE_GUID = 1
    const val EXPORT_LABEL = "adb-label\u0000"
    const val EXPORT_LEN = 64
    val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
    private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)

    class Packet(val type: Int, val payload: ByteArray)

    fun encodePacket(type: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(6 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .put(VERSION.toByte()).put(type.toByte()).putInt(payload.size).put(payload).array()

    /** Reads one packet; rejects wrong version, unknown type, empty or oversize payload (as adbd does). */
    fun readPacket(input: java.io.InputStream): Packet {
        val h = readFully(input, 6)
        val version = h[0].toInt() and 0xff
        val type = h[1].toInt() and 0xff
        if (version != VERSION) throw IOException("pairing version mismatch $version")
        if (type != TYPE_SPAKE2_MSG && type != TYPE_PEER_INFO) throw IOException("unknown pairing type $type")
        val len = ByteBuffer.wrap(h, 2, 4).order(ByteOrder.BIG_ENDIAN).int
        if (len <= 0 || len > MAX_PAYLOAD) throw IOException("bad pairing payload size $len")
        return Packet(type, readFully(input, len))
    }

    internal fun readFully(input: java.io.InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var o = 0
        while (o < n) {
            val r = input.read(b, o, n - o)
            if (r < 0) throw IOException("eof after $o of $n")
            o += r
        }
        return b
    }

    /** PeerInfo is a fixed 8192-byte struct: type byte then zero-padded data. */
    fun peerInfo(type: Int, data: ByteArray): ByteArray {
        require(data.size <= MAX_PEER_INFO_SIZE - 1)
        val b = ByteArray(MAX_PEER_INFO_SIZE)
        b[0] = type.toByte()
        System.arraycopy(data, 0, b, 1, data.size)
        return b
    }

    fun peerInfoData(info: ByteArray): Pair<Int, ByteArray> {
        if (info.size != MAX_PEER_INFO_SIZE) throw IOException("peer info size ${info.size}")
        val end = (1 until info.size).firstOrNull { info[it].toInt() == 0 } ?: info.size
        return (info[0].toInt() and 0xff) to info.copyOfRange(1, end)
    }

    /** AES-128-GCM channel with per-direction counters, as adb's Aes128Gcm. */
    class Cipher128(sharedKey: ByteArray) {
        private val key = SecretKeySpec(hkdfSha256(sharedKey, HKDF_INFO, 16), "AES")
        private var encSeq = 0L
        private var decSeq = 0L

        private fun nonce(seq: Long) = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(seq).array()

        fun encrypt(plain: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(encSeq)))
            return c.doFinal(plain).also { encSeq++ }
        }

        fun decrypt(cipherText: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(decSeq)))
            return try {
                c.doFinal(cipherText).also { decSeq++ }
            } catch (e: java.security.GeneralSecurityException) {
                throw IOException("pairing decrypt failed (wrong code?)", e)
            }
        }
    }

    /** HKDF-SHA256 with empty salt (RFC 5869), as BoringSSL HKDF(key, EVP_sha256, ikm, salt=null, info). */
    fun hkdfSha256(ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            mac.update(t); mac.update(info); mac.update(i.toByte())
            t = mac.doFinal(); out.write(t); i++
        }
        return out.toByteArray().copyOf(len)
    }
}

/** What the TLS layer must give the pairing state machine (Conscrypt on device, a fake in tests). */
interface PairingChannel {
    val input: java.io.InputStream
    val output: java.io.OutputStream
    /** RFC 5705 exporter, label "adb-label\0", no context. */
    fun exportKeyingMaterial(label: String, length: Int): ByteArray
}

/** Result of a successful pairing: the peer's (adbd) PeerInfo. */
data class PairingResult(val peerType: Int, val peerData: ByteArray)

/** One side of the pairing exchange. Used as client in the app, as server in tests. */
class PairingSession(
    private val channel: PairingChannel,
    private val isClient: Boolean,
    private val pairingCode: String,
    private val ourPeerInfo: ByteArray,
    private val spakeSeed: ByteArray? = null,
) {
    fun run(): PairingResult {
        val exported = channel.exportKeyingMaterial(PairingProtocol.EXPORT_LABEL, PairingProtocol.EXPORT_LEN)
        if (exported.size != PairingProtocol.EXPORT_LEN) throw IOException("exporter returned ${exported.size} bytes")
        val password = pairingCode.toByteArray(Charsets.UTF_8) + exported
        val spake = Spake2Ed25519(
            isClient,
            if (isClient) PairingProtocol.CLIENT_NAME else PairingProtocol.SERVER_NAME,
            if (isClient) PairingProtocol.SERVER_NAME else PairingProtocol.CLIENT_NAME,
            fixedPrivateSeed = spakeSeed,
        )
        val myMsg = spake.generateMessage(password)
        channel.output.write(PairingProtocol.encodePacket(PairingProtocol.TYPE_SPAKE2_MSG, myMsg))
        channel.output.flush()
        val theirs = PairingProtocol.readPacket(channel.input)
        if (theirs.type != PairingProtocol.TYPE_SPAKE2_MSG) throw IOException("expected SPAKE2_MSG got ${theirs.type}")
        val key = spake.processMessage(theirs.payload) ?: throw IOException("invalid SPAKE2 message")
        val cipher = PairingProtocol.Cipher128(key)

        channel.output.write(PairingProtocol.encodePacket(PairingProtocol.TYPE_PEER_INFO, cipher.encrypt(ourPeerInfo)))
        channel.output.flush()
        val pk = PairingProtocol.readPacket(channel.input)
        if (pk.type != PairingProtocol.TYPE_PEER_INFO) throw IOException("expected PEER_INFO got ${pk.type}")
        val (t, d) = PairingProtocol.peerInfoData(cipher.decrypt(pk.payload))
        return PairingResult(t, d)
    }
}
