package org.evensteven.phone.sip

import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #625: pure clock-skew classification shared by every mapping site.
 * Verification stays fully on everywhere; these tables only pin the
 * date-shaped causes (JVM certificate exceptions, engine detail text and the
 * Go x509 equivalents surfaced by the relay legs).
 */
class CertDateClockSkewTest {

    @Test
    fun expiredExceptionClassifiesExpired() {
        assertEquals(
            CertDateCause.EXPIRED,
            CertDateClockSkew.classifyThrowable(SSLException("h", CertificateExpiredException("expired"))),
        )
    }

    @Test
    fun notYetValidExceptionClassifiesNotYetValid() {
        assertEquals(
            CertDateCause.NOT_YET_VALID,
            CertDateClockSkew.classifyThrowable(SSLException("h", CertificateNotYetValidException("not yet valid"))),
        )
    }

    @Test
    fun wrappedCauseWalkFindsDateException() {
        val root = CertificateExpiredException("expired")
        val mid = RuntimeException("mid", root)
        assertEquals(CertDateCause.EXPIRED, CertDateClockSkew.classifyThrowable(SSLException("h", mid)))
    }

    @Test
    fun nonDateCertificateFailureStaysNull() {
        assertNull(CertDateClockSkew.classifyThrowable(SSLException("h", java.security.cert.CertificateException("bad chain"))))
        assertNull(CertDateClockSkew.classifyThrowable(SSLException("certificate_unknown_ca")))
        assertNull(CertDateClockSkew.classifyThrowable(null))
    }

    @Test
    fun jvmMessageMarkers() {
        assertEquals(CertDateCause.EXPIRED, CertDateClockSkew.classifyText("PKIX path validation failed: certificate expired"))
        assertEquals(CertDateCause.EXPIRED, CertDateClockSkew.classifyText("NotAfter=2020-01-01 notafter reached"))
        assertEquals(CertDateCause.NOT_YET_VALID, CertDateClockSkew.classifyText("certificate not yet valid: NotBefore=2030"))
        assertEquals(CertDateCause.NOT_YET_VALID, CertDateClockSkew.classifyText("not valid until 2030-01-01"))
        assertEquals(CertDateCause.NOT_YET_VALID, CertDateClockSkew.classifyText("NotBefore=2030 notbefore"))
    }

    @Test
    fun goX509Equivalents() {
        // Go crypto/x509 verify.go: Reason Expired carries Detail
        // "current time X is before Y" (not-yet-valid window) or "... is after Y".
        assertEquals(
            CertDateCause.NOT_YET_VALID,
            CertDateClockSkew.classifyText("x509: certificate has expired or is not yet valid: current time 2026-12-20T00:00:00Z is before 2030-01-01T00:00:00Z"),
        )
        assertEquals(
            CertDateCause.EXPIRED,
            CertDateClockSkew.classifyText("x509: certificate has expired or is not yet valid: current time 2026-12-20T00:00:00Z is after 2020-01-01T00:00:00Z"),
        )
        assertEquals(
            CertDateCause.EXPIRED,
            CertDateClockSkew.classifyText("x509: certificate has expired"),
        )
        assertEquals(
            CertDateCause.NOT_YET_VALID,
            CertDateClockSkew.classifyText("x509: certificate is not yet valid"),
        )
    }

    @Test
    fun opensslShapes() {
        assertEquals(CertDateCause.EXPIRED, CertDateClockSkew.classifyText("certificate has expired"))
        assertEquals(CertDateCause.NOT_YET_VALID, CertDateClockSkew.classifyText("certificate is not yet valid"))
    }

    @Test
    fun mixedCausesWithoutDiscriminatorStayGeneric() {
        // Go's combined verdict without the discriminating phrase is not a date hint.
        assertNull(CertDateClockSkew.classifyText("x509: certificate has expired or is not yet valid"))
    }

    @Test
    fun nonCertificateExpiryStaysNull() {
        // Issue #598: bare expiry words without a certificate word are
        // not clock-skew hints — no wrong "date is wrong" rendering.
        assertNull(CertDateClockSkew.classifyText("SIP 403 subscription expired"))
        assertNull(CertDateClockSkew.classifyText("password has expired"))
        assertNull(CertDateClockSkew.classifyText("relay token expired; renew enrollment"))
    }

    @Test
    fun unrelatedTextStaysNull() {
        assertNull(CertDateClockSkew.classifyText("connection refused"))
        assertNull(CertDateClockSkew.classifyText(""))
        assertNull(CertDateClockSkew.classifyText(null))
        assertNull(CertDateClockSkew.classifyText("handshake timed out after 5000ms"))
    }

    @Test
    fun untrustedGoTextStaysNullNoDateHint() {
        // Issue #1116: certificate-trust failures are not clock-skew
        // hints — the plain-words refusal detail must never render the
        // "Your phone's date is wrong" hint.
        assertNull(CertDateClockSkew.classifyText("x509: certificate signed by unknown authority"))
        assertNull(CertDateClockSkew.classifyText("x509: no valid chains built"))
        assertNull(CertDateClockSkew.classifyText("tls: failed to verify certificate: x509: certificate signed by unknown authority (possibly because of \"x509: cannot verify signature\")"))
        assertNull(CertDateClockSkew.classifyText("Server certificate not trusted"))
    }

    @Test
    fun validityWindowTable() {
        assertEquals(CertDateValidity.VALID, CertDateClockSkew.classifyValidity(0L, 2_000L, 1_000L))
        assertEquals(CertDateValidity.EXPIRED, CertDateClockSkew.classifyValidity(0L, 500L, 1_000L))
        assertEquals(CertDateValidity.NOT_YET_VALID, CertDateClockSkew.classifyValidity(2_000L, 3_000L, 1_000L))
    }

    @Test
    fun clockSkewDetailSuffixRendersWrongTextWithDateShapedDetail() {
        assertEquals(
            " — Your phone's date is wrong (Signaling proxy unavailable (certificate has expired))",
            CertDateClockSkew.clockSkewDetailSuffix(
                "Signaling proxy unavailable (certificate has expired)",
                "Your phone's date is wrong"
            )
        )
    }

    @Test
    fun clockSkewDetailSuffixKeepsBareDetailAndStaysEmptyForNull() {
        assertEquals(
            " — connection refused",
            CertDateClockSkew.clockSkewDetailSuffix("connection refused", "Your phone's date is wrong")
        )
        assertEquals("", CertDateClockSkew.clockSkewDetailSuffix("", "Your phone's date is wrong"))
        assertEquals("", CertDateClockSkew.clockSkewDetailSuffix(null, "Your phone's date is wrong"))
    }

    @Test
    fun clockSkewLabelRendersWrongTextOnlyForDateShapedDetail() {
        assertEquals(
            "Your phone's date is wrong (Signaling proxy unavailable (certificate has expired))",
            CertDateClockSkew.clockSkewLabel(
                "Signaling proxy unavailable (certificate has expired)",
                "Your phone's date is wrong"
            )
        )
        assertNull(CertDateClockSkew.clockSkewLabel("connection refused", "Your phone's date is wrong"))
        assertNull(CertDateClockSkew.clockSkewLabel(null, "Your phone's date is wrong"))
    }

    @Test
    fun clockSkewRenderHelpersRoundTripGateOutputToUi() {
        // Gate output: engines append detailSuffix(CertDateCause.EXPIRED) to the short error.
        val gateDetail = "Signaling proxy unavailable" + CertDateClockSkew.detailSuffix(CertDateCause.EXPIRED)
        val wrongText = "Your phone's date is wrong"
        // The UI render seam must still see the date shape: label non-null, suffix carries the hint.
        assertNotNull(CertDateClockSkew.clockSkewLabel(gateDetail, wrongText))
        assertTrue(CertDateClockSkew.clockSkewDetailSuffix(gateDetail, wrongText).contains(wrongText))
    }
}
