package org.evensteven.phone.screening.scamcallcheck

/**
 * Emergency-digits classification used by the lookup skip matrix and the
 * shared helper predicates (ES-PEI23 single owner in this package; the
 * per-line Calls owner's ScreeningRules keeps its own private copy under
 * contract 07afe5e6b - no cross-package visibility dependency).
 *
 * Bare cores 911/112/999/000 plus dialing variants: a leading '+' already
 * stripped by the caller, a leading '0' (0911/0112) and a leading NANP
 * country code '1' (+1911/+1999, i.e. 1 followed by the core) fold onto the
 * same core. Digits-only comparison after normalize: formatting never hides
 * an emergency sender, and nothing longer that merely starts with a core
 * (a 10-digit number beginning 911…) matches.
 */
object ScamCallCheckEmergency {
    fun isEmergencyDigits(digits: String): Boolean {
        if (digits.isEmpty()) return false
        val cores = setOf("911", "112", "999", "000")
        if (digits in cores) return true
        val stripped = digits.trimStart('0')
        if (stripped in cores) return true
        if (stripped.length > 3 && stripped.startsWith("1") &&
            stripped.substring(1) in cores
        ) {
            return true
        }
        return false
    }
}
