package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent

/**
 * The lookup switch must be on. Individual lines can opt out, never opt in
 * on their own. This applies both when ringing starts and before the GET.
 * A physical slot can refer to another SIM after a swap and never grants consent.
 */
object ScamCallCheckLineConsent {
    private val lookup = CallRule.lookup("scamcallcheck")

    fun forLine(lineKey: String?, config: ScreeningConfig?): LineLookupConsent? {
        if (config == null || !config.enabled) return null
        if (!config.actions.mayLookUp(ScreeningActions.ALL_LINES, lookup)) return null
        val id = lineKey?.takeIf { it.isNotBlank() } ?: return null
        if (id.startsWith(RingAccountKeys.SIM_SLOT_PREFIX)) return null // physical slot: never a consent line
        if (!lineWellFormed(id)) return null // malformed/unknown per class: never send
        return if (config.actions.mayLookUp(id, lookup)) LineLookupConsent.ENABLED else null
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
        id.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX) && id.length > RingAccountKeys.SIM_HANDLE_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIM_HANDLE_PREFIX.length)
            r.isNotEmpty() && r.all { c -> c.isLetterOrDigit() || c in "._-" }
        }
        id == RingAccountKeys.SCREENING -> false // not a call line
        else -> false
    }
}
