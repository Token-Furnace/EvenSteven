package org.evensteven.phone.simcap.adb

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.Date

/**
 * The app's adb identity: a 2048-bit RSA key pair plus a self-signed X.509
 * certificate (the TLS client certificate adbd records at pairing time) and the
 * "android pubkey" text adbd stores in its keystore (PeerInfo type 0).
 * Format reference: AOSP system/core/libcrypto_utils/android_pubkey.cpp.
 */
object AdbKeys {
    fun generate(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    /** adb's RSAPublicKey struct: len words, n0inv, n, rr, exponent (little-endian, 524 bytes for 2048-bit). */
    fun androidPubkeyStruct(pub: RSAPublicKey): ByteArray {
        val words = 64
        require(pub.modulus.bitLength() in 2041..2048) { "adb pubkey supports 2048-bit RSA only" }
        val n = pub.modulus
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32)
        val rr = BigInteger.ONE.shiftLeft(2048 * 2).mod(n)
        val out = ByteArrayOutputStream()
        fun le32(v: Long) { for (i in 0 until 4) out.write(((v shr (8 * i)) and 0xff).toInt()) }
        fun leBig(v: BigInteger, size: Int) {
            val be = v.toByteArray()
            for (i in 0 until size) { val idx = be.size - 1 - i; out.write(if (idx >= 0) be[idx].toInt() else 0) }
        }
        le32(words.toLong())
        le32(n0inv.toLong() and 0xffffffffL)
        leBig(n, 256)
        leBig(rr, 256)
        le32(pub.publicExponent.toLong())
        return out.toByteArray()
    }

    /** "BASE64(struct) user@host\0", the PeerInfo RSA payload and adb_keys line. */
    fun adbPublicKeyText(pub: RSAPublicKey, label: String = "evensteven@localhost"): ByteArray =
        (Base64.getEncoder().encodeToString(androidPubkeyStruct(pub)) + " " + label + "\u0000").toByteArray(Charsets.US_ASCII)

    /** Minimal self-signed X.509 v3 (SHA256withRSA), enough for adbd, which pins the key not the name. */
    fun selfSignedCertificate(kp: KeyPair, notBefore: Date = Date(System.currentTimeMillis() - 86_400_000L),
                              notAfter: Date = Date(System.currentTimeMillis() + 10L * 365 * 86_400_000L),
                              serial: BigInteger = BigInteger.valueOf(System.nanoTime() and 0x7fffffffffffL)): X509Certificate {
        val sigAlg = Der.seq(Der.oid("1.2.840.113549.1.1.11"), Der.nul())
        val name = Der.seq(Der.set(Der.seq(Der.oid("2.5.4.3"), Der.utf8("EvenSteven"))))
        val tbs = Der.seq(
            Der.explicit(0, Der.int(BigInteger.valueOf(2))),
            Der.int(serial), sigAlg, name,
            Der.seq(Der.utcOrGeneralized(notBefore), Der.utcOrGeneralized(notAfter)),
            name, kp.public.encoded,
        )
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(kp.private); update(tbs) }.sign()
        val cert = Der.seq(tbs, sigAlg, Der.bitString(sig))
        return CertificateFactory.getInstance("X.509").generateCertificate(cert.inputStream()) as X509Certificate
    }

    fun privateKeyOf(kp: KeyPair): PrivateKey = kp.private
}

internal object Der {
    private fun len(n: Int): ByteArray = when {
        n < 128 -> byteArrayOf(n.toByte())
        n < 256 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, body: ByteArray) = byteArrayOf(tag.toByte()) + len(body.size) + body
    fun seq(vararg p: ByteArray) = tlv(0x30, p.fold(ByteArray(0)) { a, b -> a + b })
    fun set(vararg p: ByteArray) = tlv(0x31, p.fold(ByteArray(0)) { a, b -> a + b })
    fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    fun nul() = byteArrayOf(5, 0)
    fun utf8(s: String) = tlv(0x0c, s.toByteArray())
    fun explicit(n: Int, body: ByteArray) = tlv(0xa0 + n, body)
    fun bitString(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
    fun oid(s: String): ByteArray {
        val a = s.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((a[0] * 40 + a[1]).toInt())
        for (v in a.drop(2)) {
            val groups = ArrayList<Int>(); var x = v
            do { groups.add(0, (x and 0x7f).toInt()); x = x shr 7 } while (x > 0)
            groups.forEachIndexed { i, g -> out.write(if (i < groups.size - 1) g or 0x80 else g) }
        }
        return tlv(0x06, out.toByteArray())
    }
    fun utcOrGeneralized(d: Date): ByteArray {
        val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { time = d }
        val y = c.get(java.util.Calendar.YEAR)
        val f = String.format("%02d%02d%02d%02d%02dZ", c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH),
            c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE), c.get(java.util.Calendar.SECOND))
        return if (y in 1950..2049) tlv(0x17, (String.format("%02d", y % 100) + f).toByteArray())
        else tlv(0x18, (String.format("%04d", y) + f).toByteArray())
    }
}
