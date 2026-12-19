package org.evensteven.phone.network

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.evensteven.phone.network.RelayTlsRootPoolGuard.ErrorCode
import org.evensteven.phone.network.RelayTlsRootPoolGuard.RelayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite for [RelayTlsRootPoolGuard] (video 00:06Z, #53 / #503).
 *
 * Every certificate fixture is a real, self-contained X.509v3 DER structure
 * generated below with a tiny DER writer (no BouncyCastle, no Android, no
 * keytool): the JDK [CertificateFactory] parses them exactly like a Mozilla
 * bundle entry, which keeps the test hermetic and lets each case vary the
 * subject, validity window and basicConstraints independently.
 */
class RelayTlsRootPoolGuardTest {

    // ------------------------------------------------------------------ fixtures

    private val now: Long = TestPki.utcMillis("2026-06-15T12:00:00Z")

    private fun policy(
        mode: RelayMode = RelayMode.PUBLIC,
        publicProviders: Boolean = true,
        min: Int = RelayTlsRootPoolGuard.DEFAULT_MIN_PUBLIC_ROOTS,
        labSha256: Set<String> = emptySet(),
    ): RelayTlsRootPoolGuard.RootPolicy = RelayTlsRootPoolGuard.RootPolicy(
        mode = mode,
        publicSipProvidersEnabled = publicProviders,
        minPublicRoots = min,
        nowMillis = now,
        labCaSha256 = labSha256,
    )

    private fun validate(
        pem: String,
        policy: RelayTlsRootPoolGuard.RootPolicy = policy(),
    ): RelayTlsRootPoolGuard.ValidationResult = RelayTlsRootPoolGuard.validate(pem, policy)

    private fun publicA(): String = TestPki.caPem("Public Root A", serial = 1)
    private fun publicB(): String = TestPki.caPem("Public Root B", serial = 2)
    private fun labCa(): String = TestPki.caPem("EvenSteven SIP Lab CA", org = "EvenSteven", serial = 99)

    private fun assertError(
        result: RelayTlsRootPoolGuard.ValidationResult,
        code: ErrorCode,
    ) {
        assertFalse("expected rejection, got ${result.errorCodes}", result.accepted)
        assertTrue("expected $code in ${result.errorCodes}", code in result.errorCodes)
    }

    // -------------------------------------------------------- empty / lab-only pool

    @Test
    fun empty_pem_fails_closed_as_empty_root_pool() {
        assertError(validate(""), ErrorCode.EmptyRootPool)
    }

    @Test
    fun blank_pem_fails_closed_as_empty_root_pool() {
        assertError(validate("  \n\t\r\n  "), ErrorCode.EmptyRootPool)
    }

    @Test
    fun comment_only_pem_fails_closed_as_empty_root_pool() {
        assertError(validate("# Mozilla bundle placeholder\nno certificates here\n"), ErrorCode.EmptyRootPool)
    }

    @Test
    fun lab_only_bundle_fails_in_public_mode() {
        assertError(validate(labCa(), policy(mode = RelayMode.PUBLIC)), ErrorCode.PublicRootsMissingLabOnly)
    }

    @Test
    fun lab_only_bundle_fails_in_hybrid_mode() {
        assertError(validate(labCa(), policy(mode = RelayMode.HYBRID)), ErrorCode.PublicRootsMissingLabOnly)
    }

    @Test
    fun lab_only_bundle_fails_in_lab_only_mode_when_public_providers_enabled() {
        assertError(
            validate(labCa(), policy(mode = RelayMode.LAB_ONLY, publicProviders = true)),
            ErrorCode.PublicRootsMissingLabOnly,
        )
    }

    @Test
    fun lab_only_bundle_is_accepted_in_lab_only_mode_without_public_providers() {
        val result = validate(labCa(), policy(mode = RelayMode.LAB_ONLY, publicProviders = false))
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
        assertEquals(1, result.certificates.size)
    }

    @Test
    fun lab_ca_marker_is_case_insensitive() {
        val lowerCaseLab = TestPki.caPem("evensteven sip lab ca", serial = 7)
        assertError(validate(lowerCaseLab), ErrorCode.PublicRootsMissingLabOnly)
    }

    @Test
    fun lab_ca_sha256_override_marks_an_innocently_named_certificate_as_lab() {
        val cert = TestPki.caPem("Totally Public Looking Root", serial = 8)
        val fp = TestPki.fingerprintOfPem(cert)
        assertError(
            validate(cert, policy(labSha256 = setOf(fp))),
            ErrorCode.PublicRootsMissingLabOnly,
        )
    }

    // ------------------------------------------------------------- public-root count

    @Test
    fun single_arbitrary_public_ca_is_insufficient_below_minimum() {
        assertError(validate(publicA()), ErrorCode.InsufficientPublicRoots)
    }

    @Test
    fun two_distinct_public_cas_are_accepted() {
        val result = validate(publicA() + publicB())
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
        assertEquals(2, result.certificates.size)
    }

    @Test
    fun recognized_isrg_root_is_accepted_even_below_count_minimum() {
        val isrg = TestPki.caPem("ISRG Root X1", org = "Internet Security Research Group", serial = 3)
        val result = validate(isrg)
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
    }

    @Test
    fun duplicate_public_certificate_does_not_satisfy_minimum_count() {
        val duplicated = publicA() + publicA()
        assertError(validate(duplicated), ErrorCode.InsufficientPublicRoots)
    }

    @Test
    fun public_plus_lab_is_accepted_in_hybrid_mode() {
        val result = validate(publicA() + publicB() + labCa(), policy(mode = RelayMode.HYBRID))
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
        assertEquals(3, result.certificates.size)
    }

    @Test
    fun public_plus_lab_is_accepted_in_public_mode() {
        val result = validate(publicA() + publicB() + labCa(), policy(mode = RelayMode.PUBLIC))
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
    }

    // ---------------------------------------------------------- per-certificate rejects

    @Test
    fun expired_root_is_rejected() {
        val expired = TestPki.caPem(
            "Expired Public Root",
            serial = 11,
            notBefore = TestPki.date("2020-01-01T00:00:00Z"),
            notAfter = TestPki.date("2021-01-01T00:00:00Z"),
        )
        assertError(validate(expired + publicB()), ErrorCode.ExpiredRootIncluded)
    }

    @Test
    fun not_yet_valid_root_is_rejected() {
        val future = TestPki.caPem(
            "Future Public Root",
            serial = 12,
            notBefore = TestPki.date("2028-01-01T00:00:00Z"),
            notAfter = TestPki.date("2034-01-01T00:00:00Z"),
        )
        assertError(validate(future + publicB()), ErrorCode.NotYetValidRootIncluded)
    }

    @Test
    fun non_ca_certificate_is_rejected() {
        val leaf = TestPki.caPem("Not A CA", serial = 13, isCa = false)
        assertError(validate(leaf + publicB()), ErrorCode.NonCaCertificateIncluded)
    }

    @Test
    fun malformed_certificate_pem_is_rejected() {
        val bad = "-----BEGIN CERTIFICATE-----\nnot-base64!!!\n-----END CERTIFICATE-----\n"
        assertError(validate(bad), ErrorCode.MalformedPem)
    }

    @Test
    fun unterminated_pem_block_is_rejected() {
        assertError(validate("-----BEGIN CERTIFICATE-----\nAAAA\n"), ErrorCode.MalformedPem)
    }

    @Test
    fun well_formed_base64_that_is_not_a_certificate_is_rejected() {
        val bogus = "-----BEGIN CERTIFICATE-----\n" + "aGVsbG8=" + "\n-----END CERTIFICATE-----\n"
        // aGVsbG8= is "hello", valid base64 but not DER X.509
        assertError(validate(bogus), ErrorCode.MalformedPem)
    }

    @Test
    fun private_key_block_is_rejected_and_never_trusted() {
        assertError(validate(TestPki.PRIVATE_KEY_PEM + publicA()), ErrorCode.PrivateKeyIncluded)
    }

    @Test
    fun rsa_private_key_block_is_rejected() {
        assertError(validate(TestPki.RSA_PRIVATE_KEY_PEM + publicA()), ErrorCode.PrivateKeyIncluded)
    }

    @Test
    fun empty_bundle_with_private_key_reports_private_key_not_empty_pool() {
        val result = validate(TestPki.PRIVATE_KEY_PEM)
        assertError(result, ErrorCode.PrivateKeyIncluded)
        assertFalse(ErrorCode.EmptyRootPool in result.errorCodes)
    }

    // ---------------------------------------------------------------- PEM tolerance

    @Test
    fun crlf_multicertificate_bundle_parses() {
        val crlf = (publicA() + publicB()).replace("\n", "\r\n")
        val result = validate(crlf)
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
        assertEquals(2, result.certificates.size)
    }

    @Test
    fun bag_attributes_and_leading_comments_are_ignored() {
        val noisy = "Bag Attributes\n    friendlyName: relay-root\n" + publicA() + publicB()
        val result = validate(noisy)
        assertTrue("expected acceptance, got ${result.errorCodes}", result.accepted)
        assertEquals(2, result.certificates.size)
    }

    @Test
    fun recognized_marker_does_not_rescue_a_lab_ca() {
        // Even a familiar public marker cannot out-vote an explicit lab marker.
        val tricky = TestPki.caPem("ISRG Root X1", org = "EvenSteven", serial = 14)
        assertError(validate(tricky), ErrorCode.PublicRootsMissingLabOnly)
    }

    // ----------------------------------------------------------------------- merge

    @Test
    fun merge_appends_lab_after_public_roots() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(
            publicA() + publicB(),
            labCa(),
            now,
        )
        assertTrue("expected acceptance, got ${result.errors}", result.accepted)
        assertEquals(3, result.certificates.size)
        assertEquals(0, result.duplicatesDropped)
        val publicAIndex = result.mergedPem.indexOf(TestPki.pemBody(publicA()))
        val labIndex = result.mergedPem.indexOf(TestPki.pemBody(labCa()))
        assertTrue("public root must precede lab CA", publicAIndex in 0 until labIndex)
    }

    @Test
    fun merge_dedupes_identical_certificates() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA(), publicA(), now)
        assertTrue("expected acceptance, got ${result.errors}", result.accepted)
        assertEquals(1, result.certificates.size)
        assertEquals(1, result.duplicatesDropped)
    }

    @Test
    fun merge_is_deterministic() {
        val first = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA() + publicB(), labCa(), now)
        val second = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA() + publicB(), labCa(), now)
        assertEquals(first.mergedPem, second.mergedPem)
        assertEquals(first.certificates, second.certificates)
    }

    @Test
    fun merge_preserves_public_input_order() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA() + publicB(), "", now)
        assertTrue("expected acceptance, got ${result.errors}", result.accepted)
        assertTrue(
            result.mergedPem.indexOf(TestPki.pemBody(publicA())) <
                result.mergedPem.indexOf(TestPki.pemBody(publicB())),
        )
    }

    @Test
    fun merge_moves_a_lab_cert_passed_as_public_input_behind_public_roots() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(labCa(), publicA() + publicB(), now)
        assertTrue("expected acceptance, got ${result.errors}", result.accepted)
        val labIndex = result.mergedPem.indexOf(TestPki.pemBody(labCa()))
        assertTrue(result.mergedPem.indexOf(TestPki.pemBody(publicA())) < labIndex)
        assertTrue(result.mergedPem.indexOf(TestPki.pemBody(publicB())) < labIndex)
    }

    @Test
    fun merge_rejects_private_key_block_and_emits_no_bundle() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(
            publicA() + TestPki.PRIVATE_KEY_PEM,
            "",
            now,
        )
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.PrivateKeyIncluded in result.errorCodes)
        assertFalse(result.mergedPem.contains("PRIVATE KEY"))
    }

    @Test
    fun merge_rejects_private_key_in_lab_input() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA(), TestPki.PRIVATE_KEY_PEM, now)
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.PrivateKeyIncluded in result.errorCodes)
    }

    @Test
    fun merge_rejects_non_ca_certificate() {
        val leaf = TestPki.caPem("Leaf", serial = 21, isCa = false)
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA(), leaf, now)
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.NonCaCertificateIncluded in result.errorCodes)
    }

    @Test
    fun merge_rejects_expired_certificate() {
        val expired = TestPki.caPem(
            "Expired Root",
            serial = 22,
            notBefore = TestPki.date("2019-01-01T00:00:00Z"),
            notAfter = TestPki.date("2020-01-01T00:00:00Z"),
        )
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(publicA(), expired, now)
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.ExpiredRootIncluded in result.errorCodes)
    }

    @Test
    fun merge_rejects_malformed_pem() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(
            "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n",
            "",
            now,
        )
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.MalformedPem in result.errorCodes)
    }

    @Test
    fun merge_empty_public_and_empty_lab_fails_empty_root_pool() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem("", "", now)
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.EmptyRootPool in result.errorCodes)
    }

    @Test
    fun merge_lab_only_inputs_fail_public_roots_missing_lab_only() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem("", labCa(), now)
        assertFalse(result.accepted)
        assertEquals("", result.mergedPem)
        assertTrue(ErrorCode.PublicRootsMissingLabOnly in result.errorCodes)
    }

    // ------------------------------------------------------------------- redaction

    @Test
    fun validation_toString_reports_summary_without_pem_body() {
        val result = validate(publicA() + publicB())
        val rendered = result.toString()
        assertTrue(rendered.contains("certCount=2"))
        assertTrue(rendered.contains("accepted=true"))
        assertFalse(rendered.contains("BEGIN CERTIFICATE"))
        assertFalse(rendered.contains(TestPki.pemBody(publicA())))
    }

    @Test
    fun merge_toString_reports_summary_without_key_material() {
        val result = RelayTlsRootPoolGuard.mergePublicAndOptionalLabPem(
            publicA() + TestPki.PRIVATE_KEY_PEM,
            labCa(),
            now,
        )
        val rendered = result.toString()
        assertTrue(rendered.contains("accepted=false"))
        assertTrue(rendered.contains("PrivateKeyIncluded"))
        assertFalse(rendered.contains("BEGIN"))
        assertFalse(rendered.contains(TestPki.privateKeyBody))
    }

    @Test
    fun fingerprint_is_sha256_of_the_der_certificate() {
        val result = validate(publicA() + publicB())
        val expectedA = TestPki.fingerprintOfPem(publicA())
        val summaryA = result.certificates.first { it.subject.contains("Public Root A") }
        assertEquals(expectedA, summaryA.sha256Fingerprint)
        assertTrue(summaryA.sha256Fingerprint.matches(Regex("[0-9a-f]{64}")))
    }
}

/**
 * Minimal DER/X.509 fixture factory: just enough structure for the JDK
 * CertificateFactory to parse real certificates (version, serial, signature
 * algorithm, issuer, validity, subject, RSA SPKI, basicConstraints).
 * Signatures are placeholders -- the guard reads metadata, never verifies a
 * signature.
 */
private object TestPki {

    const val privateKeyBody: String =
        "MIIBVQIBADANBgkqhkiG9w0BAQEFAASCAT8wggE7AgEAAkEA0lab0notarealkey0000"

    val PRIVATE_KEY_PEM: String = """
        -----BEGIN PRIVATE KEY-----
        $privateKeyBody
        -----END PRIVATE KEY-----
    """.trimIndent() + "\n"

    val RSA_PRIVATE_KEY_PEM: String = """
        -----BEGIN RSA PRIVATE KEY-----
        $privateKeyBody
        -----END RSA PRIVATE KEY-----
    """.trimIndent() + "\n"

    fun utcMillis(iso: String): Long {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.parse(iso).time
    }

    fun date(iso: String): Date = Date(utcMillis(iso))

    fun caPem(
        cn: String,
        org: String? = null,
        serial: Int = 1,
        notBefore: Date = date("2024-01-01T00:00:00Z"),
        notAfter: Date = date("2034-01-01T00:00:00Z"),
        isCa: Boolean = true,
    ): String = pem(certificateDer(cn, org, serial, notBefore, notAfter, isCa))

    fun pem(der: ByteArray): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII)).encodeToString(der)
        return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
    }

    fun pemBody(pem: String): String =
        pem.substringAfter("-----BEGIN CERTIFICATE-----\n").substringBefore("\n-----END CERTIFICATE-----")

    fun fingerprintOfPem(pem: String): String {
        val der = pem.substringAfter("-----BEGIN CERTIFICATE-----\n")
            .substringBefore("\n-----END CERTIFICATE-----")
            .replace("\n", "")
        val decoded = Base64.getDecoder().decode(der)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(decoded))
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xFF) }
    }

    private fun certificateDer(
        cn: String,
        org: String?,
        serial: Int,
        notBefore: Date,
        notAfter: Date,
        isCa: Boolean,
    ): ByteArray {
        val signatureAlgorithm = seq(oid("1.2.840.113549.1.1.11"), nul())
        val issuer = name(cn, org)
        val subject = name(cn, org)
        val validity = seq(utcTime(notBefore), utcTime(notAfter))
        val basicConstraints = if (isCa) {
            seq(boolean(true))
        } else {
            seq()
        }
        val extension = seq(
            oid("2.5.29.19"),
            boolean(true),
            octetString(basicConstraints),
        )
        val extensions = explicit(3, seq(extension))
        val tbs = seq(
            explicit(0, integer(BigInteger.valueOf(2))),
            integer(BigInteger.valueOf(serial.toLong())),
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

    private fun name(cn: String, org: String?): ByteArray {
        val rdns = mutableListOf<ByteArray>()
        rdns += set(seq(oid("2.5.4.3"), utf8(cn)))
        if (org != null) rdns += set(seq(oid("2.5.4.10"), utf8(org)))
        return seq(*rdns.toTypedArray())
    }

    private fun subjectPublicKeyInfo(): ByteArray {
        val algorithm = seq(oid("1.2.840.113549.1.1.1"), nul())
        val rsaKey = seq(
            integer(BigInteger("c0ffee" + "0123456789abcdef".repeat(16), 16)),
            integer(BigInteger.valueOf(65537)),
        )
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

    private fun integer(value: BigInteger): ByteArray = der(0x02, value.toByteArray())

    private fun boolean(value: Boolean): ByteArray =
        der(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun nul(): ByteArray = der(0x05, ByteArray(0))

    private fun utf8(value: String): ByteArray = der(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun octetString(value: ByteArray): ByteArray = der(0x04, value)

    private fun bitString(value: ByteArray): ByteArray = der(0x03, byteArrayOf(0) + value)

    private fun set(vararg parts: ByteArray): ByteArray = der(0x31, concat(*parts))

    private fun seq(vararg parts: ByteArray): ByteArray = der(0x30, concat(*parts))

    private fun explicit(number: Int, content: ByteArray): ByteArray = der(0xA0 + number, content)

    private fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        parts.forEach { total += it.size }
        val out = ByteArray(total)
        var offset = 0
        parts.forEach {
            System.arraycopy(it, 0, out, offset, it.size)
            offset += it.size
        }
        return out
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = content.size
        val header = when {
            length < 0x80 -> byteArrayOf(tag.toByte(), length.toByte())
            length < 0x100 -> byteArrayOf(tag.toByte(), 0x81.toByte(), length.toByte())
            length < 0x10000 -> byteArrayOf(
                tag.toByte(),
                0x82.toByte(),
                (length shr 8).toByte(),
                length.toByte(),
            )
            else -> byteArrayOf(
                tag.toByte(),
                0x83.toByte(),
                (length shr 16).toByte(),
                (length shr 8).toByte(),
                length.toByte(),
            )
        }
        return header + content
    }
}
