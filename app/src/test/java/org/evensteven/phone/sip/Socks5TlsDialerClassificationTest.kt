package org.evensteven.phone.sip

import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Socks5TlsDialerClassificationTest {

    @Test
    fun expiredCertificateClassifiesAsExpired() {
        val ex = SSLException("handshake", CertificateExpiredException("expired"))
        assertEquals(Socks5TlsDialer.FailureCategory.CertificateExpired, Socks5TlsDialer.classifyCertificateFailure(ex))
    }

    @Test
    fun notYetValidCertificateClassifiesAsNotYetValid() {
        val ex = SSLException("handshake", CertificateNotYetValidException("not yet valid"))
        assertEquals(Socks5TlsDialer.FailureCategory.CertificateNotYetValid, Socks5TlsDialer.classifyCertificateFailure(ex))
    }

    @Test
    fun otherCertificateFailureStaysGeneric() {
        val ex = SSLException("handshake", java.security.cert.CertificateException("bad chain"))
        assertEquals(Socks5TlsDialer.FailureCategory.CertificateFailed, Socks5TlsDialer.classifyCertificateFailure(ex))
    }

    @Test
    fun validCertificateWindowClassifiesValid() {
        val now = 1_000L
        assertEquals(
            Socks5TlsDialer.CertificateValidity.VALID,
            Socks5TlsDialer.classifyCertificateValidity(0L, 2_000L, now),
        )
    }

    @Test
    fun expiredWindowClassifiesExpired() {
        assertEquals(
            Socks5TlsDialer.CertificateValidity.EXPIRED,
            Socks5TlsDialer.classifyCertificateValidity(0L, 500L, 1_000L),
        )
    }

    @Test
    fun notYetValidWindowClassifiesNotYetValid() {
        assertEquals(
            Socks5TlsDialer.CertificateValidity.NOT_YET_VALID,
            Socks5TlsDialer.classifyCertificateValidity(2_000L, 3_000L, 1_000L),
        )
    }

    @Test
    fun isCertificateDateFailureTrueForDateIssues() {
        assertTrue(Socks5TlsDialer.isCertificateDateFailure(SSLException("x", CertificateExpiredException("e"))))
    }
}
