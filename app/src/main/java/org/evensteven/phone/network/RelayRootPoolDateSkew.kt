package org.evensteven.phone.network

import java.io.File
import org.evensteven.phone.network.RelayTlsRootPoolGuard.ErrorCode
import org.evensteven.phone.sip.CertDateCause
import org.evensteven.phone.sip.CertDateClockSkew

/**
 * Issue #625: production caller for [RelayTlsRootPoolGuard]'s date
 * classification. The guard's `ExpiredRootIncluded`/`NotYetValidRootIncluded`
 * verdicts vs the wall clock are exactly the clock-skew causes for relay TLS
 * legs (a date-skewed root pool fails every chain fail-closed), so the
 * classification is wired here instead of staying test-only.
 *
 * Verification is never weakened: this only classifies; the Go bridge still
 * verifies every leg against the pool and still fails closed.
 */
fun relayRootPoolDateCause(pemPath: String): CertDateCause? {
    val file = File(pemPath).takeIf { it.isFile } ?: return null
    val pem = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
    val result = RelayTlsRootPoolGuard.validate(
        pem,
        RelayTlsRootPoolGuard.RootPolicy(nowMillis = System.currentTimeMillis()),
    )
    val codes = result.errorCodes
    return when {
        ErrorCode.NotYetValidRootIncluded in codes -> CertDateCause.NOT_YET_VALID
        ErrorCode.ExpiredRootIncluded in codes -> CertDateCause.EXPIRED
        else -> null
    }
}

/** Category-only clock-skew hint line for the SIP log (never hosts or PEM). */
fun relayRootPoolDateSkewLogLine(cause: CertDateCause): String =
    "relay root pool contains date-skewed roots ($cause) — relay TLS legs fail closed; check the device clock (#625)"
