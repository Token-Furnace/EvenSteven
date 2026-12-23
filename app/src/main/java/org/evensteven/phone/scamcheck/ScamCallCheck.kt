package org.evensteven.phone.scamcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckEmergency
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckNumbers

/**
 * Shared reporting helper (ES-PEI23 ENGINE single-writer file, board-agreed
 * interface 01:58Z/02:0xZ): pure Kotlin, no Android deps. SMS23 report slice
 * and the call-history Report action import these verbatim; NO duplicate
 * template/eligibility logic anywhere. Owner per file: PEI23 engine slice.
 *
 * Trusted fixed template ONLY: https://scamcallcheck.com/number/{canonical
 * international digits}#report - never any response link or arbitrary URL
 * (provider response-link fields are never used). Hostile digits rejected.
 */
object ScamCallCheck {

    /** Canonical international digits (E.164, country code included, digits only, no '+'), or null. */
    fun canonicalInternationalDigits(number: String?, homeCountry: String?): String? =
        ScamCallCheckNumbers.canonicalInternationalDigits(number, homeCountry)

    /**
     * Trusted fixed template ONLY, built from validated digits; hostile digits
     * (not ^[0-9]{8,15}$) rejected hard - never build a report URL from them.
     */
    fun reportUrl(validatedDigits: String): String {
        require(VALIDATED_DIGITS.matches(validatedDigits)) {
            "hostile digits must never build a report URL"
        }
        return REPORT_URL_PREFIX + validatedDigits + REPORT_URL_SUFFIX
    }

    /** Anonymous or withheld sender: blank sender, or an address-style (RFC 3323 anonymity / URI) sender. */
    fun isAnonymous(number: String?): Boolean {
        val raw = number?.trim() ?: return true
        return raw.isBlank() || raw.contains('@')
    }

    /** Ambiguous sender: digits exist but no readable international form. */
    fun isAmbiguous(number: String?, homeCountry: String?): Boolean {
        if (isAnonymous(number)) return false
        val raw = number ?: return false
        if (!raw.any { it in '0'..'9' }) return false
        return canonicalInternationalDigits(raw, homeCountry) == null
    }

    /** Non-dialable sender: letters or characters that never collapse to digits. */
    fun isNonDialable(number: String?): Boolean {
        val raw = number ?: return false
        val trimmed = raw.trim()
        if (trimmed.any { it.isLetter() }) return true
        // Raw guard per class: # * pause/wait p/w/, must never silently
        // transform into a different dialable number - ineligible fail-closed.
        if (trimmed.any { it in "#*,;/" }) return true
        val dialable = trimmed.all { it in '0'..'9' || it in "+-.() " }
        return !dialable
    }

    /** Emergency-sender digit test: bare cores plus dialing variants (911/112/999/000). */
    fun isEmergencyDigits(digits: String): Boolean = ScamCallCheckEmergency.isEmergencyDigits(digits)

    private const val REPORT_URL_PREFIX = "https://scamcallcheck.com/number/"
    private const val REPORT_URL_SUFFIX = "#report"
    private val VALIDATED_DIGITS = Regex("^[0-9]{8,15}$")
}
