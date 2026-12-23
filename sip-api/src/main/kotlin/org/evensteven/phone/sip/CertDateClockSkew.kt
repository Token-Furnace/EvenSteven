package org.evensteven.phone.sip

import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException

/**
 * Pure clock-skew classification for certificate date failures (issue #625).
 *
 * Device clock skewed past a certificate's validity window makes every
 * fail-closed TLS verification report a date error. The verification itself
 * stays fully on everywhere; this object only maps the date-shaped causes to a
 * dedicated reason so surfaces can render "Your phone's date is wrong" instead
 * of a bare TLS error.
 *
 * One implementation shared by every mapping site (JVM `SSLHandshakeException`
 * causes, engine detail text, relay event reasons and Go x509 error text):
 * engine modules that cannot see [org.evensteven.phone.sip.Socks5TlsDialer]
 * use this object directly.
 */
enum class CertDateCause {
    /** Peer/root certificate is expired relative to the wall clock. */
    EXPIRED,
    /** Peer/root certificate is not yet valid relative to the wall clock. */
    NOT_YET_VALID,
}

/** Wall-clock validity of a certificate window. */
enum class CertDateValidity { VALID, EXPIRED, NOT_YET_VALID }

object CertDateClockSkew {

    /**
     * Walks [throwable] and its causes for a certificate date failure.
     * Returns the cause, or null when the failure is not date-shaped
     * (unknown CA, hostname mismatch, bad chain, TLS alert, ...).
     */
    fun classifyThrowable(throwable: Throwable?): CertDateCause? {
        var cause: Throwable? = throwable
        while (cause != null) {
            when (cause) {
                is CertificateExpiredException -> return CertDateCause.EXPIRED
                is CertificateNotYetValidException -> return CertDateCause.NOT_YET_VALID
            }
            classifyText(cause.message)?.let { return it }
            cause = cause.cause
        }
        return null
    }

    /**
     * Classifies free-form failure text (engine detail strings, relay event
     * reasons, Go x509 error text, native log lines). Covers the JVM security
     * message shapes and the Go x509 equivalents surfaced by the relay legs.
     */
    fun classifyText(text: String?): CertDateCause? {
        val haystack = text?.lowercase().orEmpty()
        if (haystack.isEmpty()) return null
        val notYetValid = NOT_YET_VALID_MARKERS.any { haystack.contains(it) }
        // Bare expiry words only count with a certificate word present
        // (#598): "SIP 403 subscription expired" / "password has expired"
        // are not clock-skew hints. The cert-shaped "notafter" marker
        // (ASN.1 field name) stands alone, as before.
        val expired = haystack.contains("notafter") ||
            (haystack.contains("certificate") && EXPIRED_MARKERS.any { haystack.contains(it) })
        // Go's combined verdict carries the discriminating phrase itself.
        if (haystack.contains("is after")) return CertDateCause.EXPIRED
        if (haystack.contains("is before")) return CertDateCause.NOT_YET_VALID
        return when {
            notYetValid && expired -> null // mixed causes: stay generic, do not guess
            notYetValid -> CertDateCause.NOT_YET_VALID
            expired -> CertDateCause.EXPIRED
            else -> null
        }
    }

    /** True when [text] names a certificate date failure (clock-skew candidate). */
    fun isClockSkewText(text: String?): Boolean = classifyText(text) != null

    /**
     * Detail suffix naming a date cause in classifier-recognized words
     * (#625 relay-setup leg): engines append it to the refusal detail
     * so existing surfaces classify it and render the dedicated
     * clock-skew reason. Empty for null (defensive).
     */
    fun detailSuffix(cause: CertDateCause?): String = when (cause) {
        CertDateCause.EXPIRED -> " (certificate has expired)"
        CertDateCause.NOT_YET_VALID -> " (certificate is not yet valid)"
        null -> ""
    }

    /**
     * Render-seam suffix for refusal details (#598 audit cell E): a detail
     * already naming a certificate date failure renders " — <wrongText>
     * (<detail>)" so the call refusal surface shows the localized
     * clock-skew hint with the underlying short error instead of the bare TLS
     * error; any other non-blank detail keeps the plain " — <detail>" shape
     * and null/blank stays empty. (The message gate renders its own
     * upstream two-line form; see CertDateRenderSeamTest.)
     */
    fun clockSkewDetailSuffix(detail: String?, wrongText: String): String = when {
        detail.isNullOrBlank() -> ""
        isClockSkewText(detail) -> " — $wrongText ($detail)"
        else -> " — $detail"
    }

    /**
     * Settings-line clock-skew label (#598 audit cell E): a detail naming a
     * certificate date failure renders as "$wrongText (<detail>)" in place of
     * the bare detail; anything else (non-date, null/blank) returns null and
     * the caller falls through to its own branches unchanged.
     */
    fun clockSkewLabel(detail: String?, wrongText: String): String? =
        if (isClockSkewText(detail)) "$wrongText ($detail)" else null

    /** Pure wall-clock classification of a certificate validity window. */
    fun classifyValidity(notBeforeMillis: Long, notAfterMillis: Long, nowMillis: Long): CertDateValidity = when {
        nowMillis < notBeforeMillis -> CertDateValidity.NOT_YET_VALID
        nowMillis > notAfterMillis -> CertDateValidity.EXPIRED
        else -> CertDateValidity.VALID
    }

    private val NOT_YET_VALID_MARKERS = listOf(
        "not yet valid",
        "not valid until",
        "notbefore",
        "is not yet valid",
        "certificate is not yet valid",
    )

    // Matched only alongside a "certificate" word (see classifyText);
    // "notafter" is checked independently there.
    private val EXPIRED_MARKERS = listOf(
        "expired",
        "has expired",
        "certificate has expired",
    )
}
