package org.evensteven.phone.scamcallcheck

import android.content.Context
import android.telephony.SubscriptionManager
import org.evensteven.phone.EvenStevenApp
import java.util.Locale

/**
 * Per-line verified home country (ES-PEI23 ENGINE-REAL repair): the caller's
 * number is read in the country of the line the call arrived on, verified per
 * line from that line's own subscription. The old default derivation (any SIM,
 * else network, else locale) is not per-line verified; when the line cannot be
 * attributed and the active SIMs disagree (cross-SIM uncertain) no send
 * happens: null country makes national numbers ineligible fail-closed.
 */
fun verifiedHomeCountry(context: Context, subscriptionId: Int?): String? {
    val manager = context.getSystemService(SubscriptionManager::class.java)
    val subs = try {
        manager?.activeSubscriptionInfoList.orEmpty()
    } catch (t: Throwable) {
        emptyList()
    }
    if (subs.isEmpty()) return null
    // Unknown/missing line region: NEVER infer from any other SIM - an unrelated
    // cellular SIM does not establish this line's country (cross-SIM fix).
    if (subscriptionId == null) return null
    val mine = subs.firstOrNull { it.subscriptionId == subscriptionId }
    val own = mine?.countryIso?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
    return own
}

/** Per-line verified country for a call record's line; cross-SIM uncertain never sends. */
fun verifiedHomeCountryForLine(context: Context, lineId: org.evensteven.phone.model.CallLineId?): String? {
    val sim = lineId as? org.evensteven.phone.model.CallLineId.Sim
    val binding = sim?.let { sid ->
        EvenStevenApp.instance.simRepository.inventory.value.bindings.firstOrNull { it.descriptor.id == sid }
    }
    return verifiedHomeCountry(context, binding?.subscriptionId)
}
