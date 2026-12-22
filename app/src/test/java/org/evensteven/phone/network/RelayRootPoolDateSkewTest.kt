package org.evensteven.phone.network

import java.io.File
import java.math.BigInteger
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #625: production wiring for [RelayTlsRootPoolGuard]'s date
 * classification. Hand-built DER mirrors the guard's own test fixtures
 * (metadata only, signatures are placeholders).
 */
class RelayRootPoolDateSkewTest {

    // Kotlin 2.5 promotes kotlin.io.createTempFile to a deprecation ERROR
    // (insecure default temp dir); use java.io.File instead.
    private fun tempPemFile(name: String): File =
        File.createTempFile(name.substringBeforeLast('.'), "." + name.substringAfterLast('.')).apply { deleteOnExit() }

    @Test
    fun nonexistentOrUnreadablePoolYieldsNull() {
        assertNull(relayRootPoolDateCause("/nonexistent/relay-roots.pem"))
        val empty = tempPemFile("empty.pem").apply { writeText("") }
        assertNull(relayRootPoolDateCause(empty.absolutePath))
    }

    @Test
    fun healthyPoolYieldsNull() {
        val pem = caPem("Healthy Test Root", notAfter = futureDate())
        val file = tempPemFile("healthy.pem").apply { writeText(pem) }
        assertNull(relayRootPoolDateCause(file.absolutePath))
    }

    @Test
    fun expiredRootClassifiesExpired() {
        val pem = caPem("Expired Test Root", notAfter = pastDate())
        val file = tempPemFile("expired.pem").apply { writeText(pem) }
        assertEquals(org.evensteven.phone.sip.CertDateCause.EXPIRED, relayRootPoolDateCause(file.absolutePath))
    }

    @Test
    fun notYetValidRootClassifiesNotYetValid() {
        val pem = caPem("Future Test Root", notBefore = futureFarDate())
        val file = tempPemFile("future.pem").apply { writeText(pem) }
        assertEquals(org.evensteven.phone.sip.CertDateCause.NOT_YET_VALID, relayRootPoolDateCause(file.absolutePath))
    }

    @Test
    fun skewLogLineIsCategoryOnly() {
        val line = relayRootPoolDateSkewLogLine(org.evensteven.phone.sip.CertDateCause.EXPIRED)
        assertEquals(
            "relay root pool contains date-skewed roots (EXPIRED) — relay TLS legs fail closed; check the device clock (#625)",
            line,
        )
    }

    // ------------------------------------------------------------- hand-built DER

    private fun caPem(cn: String, notBefore: Date = Date(0), notAfter: Date = futureDate()): String {
        val der = certificateDer(cn, notBefore, notAfter)
        val body = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII)).encodeToString(der)
        return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
    }

    private fun certificateDer(cn: String, notBefore: Date, notAfter: Date): ByteArray {
        val signatureAlgorithm = seq(oid("1.2.840.113549.1.1.11"), nul())
        val issuer = name(cn)
        val subject = name(cn)
        val validity = seq(utcTime(notBefore), utcTime(notAfter))
        val basicConstraints = seq(boolean_(true))
        val extension = seq(oid("2.5.29.19"), boolean_(true), octetString(basicConstraints))
        val extensions = explicit(3, seq(extension))
        val tbs = seq(
            explicit(0, integer(BigInteger.valueOf(2))),
            integer(BigInteger.valueOf(1)),
            signatureAlgorithm,
            issuer,
            validity,
            subject,
            subjectPublicKeyInfo(),
            extensions,
        )
        val signatureValue = bitString(ByteArray(128) { (0x40 + it).toByte() })
        return seq(tbs, signatureAlgorithm, signatureValue)
    }

    private fun name(cn: String): ByteArray {
        val rdn = set(seq(oid("2.5.4.3"), utf8(cn)))
        return seq(rdn)
    }

    private fun subjectPublicKeyInfo(): ByteArray {
        val algorithm = seq(oid("1.2.840.113549.1.1.1"), nul())
        val rsaKey = seq(integer(BigInteger("c0ffee" + "0123456789abcdef".repeat(16), 16)), integer(BigInteger.valueOf(65537)))
        return seq(algorithm, bitString(rsaKey))
    }

    private fun utcTime(date: Date): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return der(0x17, format.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val body = ArrayList<Byte>()
        fun encodeArc(value: Long) {
            if (value == 0L) {
                body.add(0)
                return
            }
            val chunks = ArrayList<Byte>()
            var remaining = value
            while (remaining > 0) {
                chunks.add((remaining and 0x7F).toByte())
                remaining = remaining shr 7
            }
            for (index in chunks.indices.reversed()) {
                val chunk = chunks[index].toInt()
                body.add(if (index == 0) chunk.toByte() else (chunk or 0x80).toByte())
            }
        }
        encodeArc(arcs[0] * 40 + arcs[1])
        arcs.drop(2).forEach(::encodeArc)
        return der(0x06, body.toByteArray())
    }

    private fun pastDate(): Date {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.parse("2020-01-01")
    }

    // Cert dates are generated relative to the runner's clock so classification
    // stays correct on any date (fixed 2030/2034 literals would flip the
    // notYetValid/healthy verdicts once "now" passes them). Margins are years, so
    // ordinary clock skew between fixture build and guard call cannot flip them.
    private fun futureDate(): Date =
        Date(System.currentTimeMillis() + 3650L * 24 * 3600 * 1000)

    private fun futureFarDate(): Date =
        Date(System.currentTimeMillis() + 1095L * 24 * 3600 * 1000)

    private fun seq(vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { acc, p -> acc + p }
        return der(0x30, body)
    }

    private fun set(body: ByteArray): ByteArray = der(0x31, body)
    private fun integer(value: BigInteger): ByteArray = der(0x02, value.toByteArray())
    private fun utf8(text: String): ByteArray = der(0x0C, text.toByteArray(Charsets.US_ASCII))
    private fun nul(): ByteArray = der(0x05, ByteArray(0))
    private fun boolean_(value: Boolean): ByteArray = der(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00.toByte()))
    private fun octetString(body: ByteArray): ByteArray = der(0x04, body)
    private fun bitString(body: ByteArray): ByteArray = der(0x03, byteArrayOf(0x00) + body)
    private fun explicit(tag: Int, body: ByteArray): ByteArray = der(0xA0 + tag, body)
    private fun der(tag: Int, body: ByteArray): ByteArray {
        val length = when {
            body.size < 0x80 -> byteArrayOf(body.size.toByte())
            else -> {
                val bytes = body.size.toBigInteger().toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
                byteArrayOf((0x80 or bytes.size).toByte()) + bytes
            }
        }
        return byteArrayOf(tag.toByte()) + length + body
    }
}
