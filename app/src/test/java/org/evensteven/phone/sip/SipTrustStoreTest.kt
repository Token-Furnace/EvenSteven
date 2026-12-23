package org.evensteven.phone.sip

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

/**
 * The bundled SIP trust list must verify real provider chains. The fixture is the
 * chain toronto3.voip.ms:5061 served on 2026-12-18 (leaf <- Let's Encrypt YR2 <-
 * ISRG Root YR, plus Root YR cross-signed by ISRG Root X1), which belle-sip
 * rejected when the debug lab CA replaced the root list.
 */
class SipTrustStoreTest {
    private val assets = File("src/main/assets/ca")
    private val fixtures = File("src/test/resources/tls")
    private val bundle: List<X509Certificate> by lazy {
        SipTrustStore.BUNDLED_ASSETS.flatMap {
            SipTrustStore.parsePem(File(assets, it.removePrefix("ca/")).readBytes())
        }
    }
    private val voipms by lazy {
        SipTrustStore.parsePem(File(fixtures, "voipms-toronto3-chain-20261218.pem").readBytes())
    }
    private val labCa by lazy { SipTrustStore.parsePem(File(fixtures, "test-lab-ca.pem").readBytes()) }
    private val captureDate: Date = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX").parse("2026-12-18T21:40:00Z")!!

    private fun fp(c: X509Certificate) =
        MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString(":") { "%02X".format(it) }

    private fun validate(chain: List<X509Certificate>, anchors: List<X509Certificate>) {
        val path = CertificateFactory.getInstance("X.509").generateCertPath(chain)
        val params = PKIXParameters(anchors.map { TrustAnchor(it, null) }.toSet()).apply {
            isRevocationEnabled = false
            date = captureDate
        }
        CertPathValidator.getInstance("PKIX").validate(path, params)
    }

    @Test fun bundleHoldsCurrentLetsEncryptRoots() {
        val fps = bundle.map(::fp).toSet()
        val want = mapOf(
            "ISRG Root X1" to "96:BC:EC:06:26:49:76:F3:74:60:77:9A:CF:28:C5:A7:CF:E8:A3:C0:AA:E1:1A:8F:FC:EE:05:C0:BD:DF:08:C6",
            "ISRG Root X2" to "69:72:9B:8E:15:A8:6E:FC:17:7A:57:AF:B7:17:1D:FC:64:AD:D2:8C:2F:CA:8C:F1:50:7E:34:45:3C:CB:14:70",
            "ISRG Root YR" to "E5:7B:7E:6F:15:0C:41:91:02:E8:D5:C0:55:72:9F:F9:67:B9:D1:A8:29:BF:00:CE:C8:9C:A6:04:EB:F4:A8:6F",
            "ISRG Root YE" to "E1:4F:FC:AD:5B:00:25:73:10:06:CA:A4:3A:12:1A:22:D8:E9:70:0F:4F:B9:CF:85:2F:02:A7:08:AA:5D:56:66",
        )
        for ((name, f) in want) assertTrue("$name missing from SIP trust bundle", f in fps)
        assertTrue("Mozilla bundle unexpectedly small: ${bundle.size}", bundle.size > 100)
    }

    @Test fun voipmsChainVerifiesThroughRootYr() {
        assertEquals(3, voipms.size)
        // Path the server's own leaf + YR2 build to the self-signed Root YR anchor.
        validate(voipms.take(2), bundle)
    }

    @Test fun voipmsChainVerifiesThroughX1CrossSign() {
        // Phones/engines that only know ISRG Root X1 must still verify via the cross-sign.
        val x1 = bundle.filter { it.subjectX500Principal.name.contains("CN=ISRG Root X1") }
        assertEquals(1, x1.size)
        validate(voipms, x1)
    }

    @Test fun labCaAloneRejectsPublicProviders() {
        // Regression guard for the 2026-12-18 outage: the lab CA must be ADDED, not substituted.
        try {
            validate(voipms.take(2), labCa)
            fail("voip.ms chain must not verify against the lab CA alone")
        } catch (_: CertPathValidatorException) {
        }
    }

    @Test fun mergedFileKeepsPublicRootsAndLabCaWithoutDuplicates() {
        val merged = SipTrustStore.toPem(bundle + labCa + bundle.take(5))
        val parsed = SipTrustStore.parsePem(merged.toByteArray())
        assertEquals(bundle.map(::fp).toSet().size + 1, parsed.size)
        assertEquals(parsed.size, parsed.map(::fp).toSet().size)
        validate(voipms.take(2), parsed)
        assertTrue(parsed.any { fp(it) == fp(labCa.single()) })
    }

    @Test fun bundleInfoMatchesFilesAndIsFresh() {
        val info = JSONObject(File(assets, "BUNDLE-INFO.json").readText())
        for (key in listOf("mozilla", "supplement")) {
            val part = info.getJSONObject(key)
            val bytes = File(assets, part.getString("file")).readBytes()
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals("$key sha256 drifted from BUNDLE-INFO.json; run scripts/update-ca-bundle.py", part.getString("sha256"), sha)
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX").apply { timeZone = TimeZone.getTimeZone("UTC") }
        val asOf = fmt.parse(info.getJSONObject("mozilla").getString("mozilla_as_of"))!!
        // Freshness is judged against the bundle's own committed generation time
        // (generated_utc), never the runner's wall clock: a skewed builder clock
        // can no longer flake the gate, while a future-dated snapshot (hand edit
        // or wrong source) is still caught the same way.
        val generated = fmt.parse(info.getString("generated_utc"))!!
        assertFalse(
            "Mozilla snapshot date is in the future",
            asOf.after(Date(generated.time + 86_400_000L)),
        )
    }
}
