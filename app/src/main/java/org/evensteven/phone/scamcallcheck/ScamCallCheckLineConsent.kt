package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent

/**
 * Line-aware lookup consent seam (ES-PEI23 OBSERVES only; owner of per-line
 * CALLS storage/UI/migration: claude-screening). Consent reads the owner store
 * [ScreeningConfig.actions] read-only, contract not-null: unknown or malformed
 * line identities, unresolved handle/slot fallback and unclear or OFF
 * consent never send (fail-closed); only an explicit WARN on the line or on all
 * lines transmits, while calls screening is enabled at all.
 *
 * ES-PEI23 obs4 repair: a physical-slot key (`sim-slot:<n>`) is never a consent
 * line. The slot is not the SIM's identity: across SIM swaps whichever SIM sits
 * in the slot would inherit the cell, so slot keys fail closed here even with an
 * explicit slot cell or all-lines Warn. Consent lines are per line only: the
 * subscription id or the SIM handle id.
 *
 * No debug override, no testOverride in any prod path: the seam is a pure
 * read of the owner store; lab/test harnesses set the owner store itself.
 */
object ScamCallCheckLineConsent {

    /**
     * [LineLookupConsent] for [lineKey]: ENABLED only when the owner store says
     * the caller's number may be sent (explicit WARN for this line or all
     * lines, master calls screening enabled). null/OFF/unknown/malformed =>
     * null (never send, fail-closed) so callers treat anything unclear as off.
     * A slot key fails closed whatever the store says (see object doc).
     */
    fun forLine(lineKey: String?, config: ScreeningConfig?): LineLookupConsent? {
        if (config == null) return null // owner store absent: fail-closed, never send
        if (!config.enabled) return null // master gate off: no lookup anywhere
        val id = lineKey?.takeIf { it.isNotBlank() } ?: return null
        if (id.startsWith(RingAccountKeys.SIM_SLOT_PREFIX)) return null // physical slot: never a consent line
        if (!lineWellFormed(id)) return null // malformed/unknown per class: never send
        // Owner contract ScreeningActions.mayLookUp(line, rule): line != null &&
        // line != UNKNOWN_SIM && rule.isLookup && actionFor(line, rule) == WARN.
        // Unknown sentinel (sim:unknown) and unresolved handle/slot fallback are
        // excluded by the contract itself; all-lines Warn alone never sends for
        // an unknown line.
        val maySend = config.actions.mayLookUp(id, CallRule.lookup("scamcallcheck"))
        return if (maySend) LineLookupConsent.ENABLED else null
    }

    /** Well-formed line identity per class; anything else never sends. */
    private fun lineWellFormed(id: String): Boolean = when {
        id == RingAccountKeys.SIM_UNKNOWN_REFUSED -> false // #844 marker: not a storage key, never a consent line
        id == RingAccountKeys.SIP_UNKNOWN_REFUSED -> false // #844 marker: not a storage key, never a consent line
        id.startsWith(RingAccountKeys.SIP_PREFIX) && id.length > RingAccountKeys.SIP_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIP_PREFIX.length)
            r.isNotEmpty() && r.all { c -> c.isLetterOrDigit() || c in "._-" }
        }
        id.startsWith(RingAccountKeys.SIM_PREFIX) && id.length > RingAccountKeys.SIM_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIM_PREFIX.length)
            r.isNotEmpty() && r.all { it.isDigit() } && r == r.toIntOrNull()?.toString() && (r.toIntOrNull() ?: -1) >= 0
        }
        id.startsWith(RingAccountKeys.SIM_SLOT_PREFIX) && id.length > RingAccountKeys.SIM_SLOT_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIM_SLOT_PREFIX.length)
            r.isNotEmpty() && r.all { it.isDigit() } && r == r.toIntOrNull()?.toString() && (r.toIntOrNull() ?: -1) >= 0
        }
        id.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX) && id.length > RingAccountKeys.SIM_HANDLE_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIM_HANDLE_PREFIX.length)
            r.isNotEmpty() && r.all { c -> c.isLetterOrDigit() || c in "._-" }
        }
        id == RingAccountKeys.SCREENING -> false // not a call line
        else -> false
    }
}
