package org.evensteven.phone.screening.scamcallcheck

import org.evensteven.phone.screening.CallerCountry

/**
 * Emergency-digits classification used by the lookup skip matrix and the
 * shared helper predicates (ES-PEI23 single owner in this package; the
 * per-line Calls owner's ScreeningRules keeps its own private copy under
 * contract 07afe5e6b - no cross-package visibility dependency).
 *
 * Global cores 911/112/999/000 plus dialing variants: a leading '+' already
 * stripped by the caller, a leading '0' (0911/0112) and a leading NANP
 * country code '1' (+1911/+1999, i.e. 1 followed by the core) fold onto the
 * same core. Digits-only comparison after normalize: formatting never hides
 * an emergency sender, and nothing longer that merely starts with a core
 * (a 10-digit number beginning 911…) matches.
 *
 * Local cores (review #1180 gap5): emergency numbers that belong to one
 * country's local plan instead of the global four. Known local cores are
 * classified per country (CL 133/131, CO 123, …). Every locale whose local
 * cores this tree does not know is FAIL-SAFE: its core-shaped digits are
 * protected exactly like emergency digits - never looked up, never
 * reported, never documented as sent - because the tree cannot prove they
 * are not an emergency number. Known-country cores fold the same way as
 * global ones (bare core, leading '0' stripped, country calling code in
 * front for the international dial of the core); nothing longer that
 * merely starts with a local core matches.
 */
object ScamCallCheckEmergency {

    private val GLOBAL_CORES = setOf("911", "112", "999", "000")

    /**
     * Known local emergency cores by ISO 3166-1 alpha-2 country (public
     * emergency numbers only; review-named CL 133/131, CO 123 first).
     */
    private val KNOWN_LOCAL_CORES = mapOf(
        "CL" to setOf("133", "131"),
        "CO" to setOf("123"),
    )

    /** Global-core test, unchanged contract: 911/112/999/000 and dialing variants. */
    fun isEmergencyDigits(digits: String): Boolean {
        if (digits.isEmpty()) return false
        if (digits in GLOBAL_CORES) return true
        val stripped = digits.trimStart('0')
        if (stripped in GLOBAL_CORES) return true
        if (stripped.length > 3 && stripped.startsWith("1") &&
            stripped.substring(1) in GLOBAL_CORES
        ) {
            return true
        }
        return false
    }

    /**
     * The country whose known local core [digits] folds onto, or null. The
     * device's [homeCountry] is checked first, then the country the digits
     * themselves belong to, so a caller from Chile is protected wherever the
     * device sits.
     */
    fun knownLocalCoreCountry(digits: String, homeCountry: String?): String? {
        if (digits.isEmpty()) return null
        val stripped = digits.trimStart('0')
        val candidates = linkedSetOf<String>()
        homeCountry?.uppercase()?.let { candidates.add(it) }
        CallerCountry.countryForInternationalDigits(stripped)?.let { candidates.add(it) }
        for (iso in candidates) {
            val cores = KNOWN_LOCAL_CORES[iso] ?: continue
            val cc = CallerCountry.callingCode(iso)
            for (core in cores) {
                if (digits == core || stripped == core) return iso
                if (cc != null && cc != "1" && (digits == cc + core || stripped == cc + core)) {
                    return iso
                }
            }
        }
        return null
    }

    /**
     * Core-shaped digits (all digits, short like a local emergency core)
     * that match no known core. Fail-safe default (review #1180 gap5): the
     * locale's local cores are unknown, so the digits are protected as if
     * emergency - never looked up, never reported, never documented as sent.
     */
    fun isUnknownLocalCore(digits: String, homeCountry: String?): Boolean {
        if (digits.isEmpty()) return false
        if (!digits.all { it in '0'..'9' }) return false
        if (digits.length !in 2..4) return false
        if (isEmergencyDigits(digits)) return false
        if (knownLocalCoreCountry(digits, homeCountry) != null) return false
        return true
    }

    /**
     * Protected emergency sender in digits space: a global core, a known
     * local core of the device's home country or of the number itself, or -
     * fail-safe - an unknown locale's core-shaped digits.
     */
    fun isProtectedEmergencyDigits(digits: String, homeCountry: String?): Boolean =
        isEmergencyDigits(digits) ||
            knownLocalCoreCountry(digits, homeCountry) != null ||
            isUnknownLocalCore(digits, homeCountry)
}
