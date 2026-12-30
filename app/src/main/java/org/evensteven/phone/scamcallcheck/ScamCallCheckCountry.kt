package org.evensteven.phone.scamcallcheck

import android.content.Context
import android.telephony.TelephonyManager
import java.util.Locale

/**
 * Resolves the phone's home country for ScamCallCheck lookup/report.
 *
 * When [subscriptionId] is provided (cellular call on a specific SIM), resolves
 * from that subscription's telephony; otherwise falls back to the device-level
 * home country (SIM, then network, then locale). Returns an uppercase ISO
 * country code or null when unresolvable.
 */
fun verifiedHomeCountry(context: Context, subscriptionId: Int?): String? {
    val telephony = context.getSystemService(TelephonyManager::class.java) ?: return null
    val iso = if (subscriptionId != null) {
        // Subscription-specific telephony for dual-SIM devices.
        runCatching {
            telephony.createForSubscriptionId(subscriptionId)?.simCountryIso
        }.getOrNull()
    } else null
    return sequenceOf(
        { iso },
        { telephony.simCountryIso },
        { telephony.networkCountryIso },
        { Locale.getDefault().country },
    )
        .map { runCatching(it).getOrNull() }
        .firstOrNull { !it.isNullOrBlank() }
        ?.uppercase(Locale.ROOT)
}

/**
 * The phone's own home country for the online caller lookup, clear only: the
 * SIM's country ISO. [verifiedHomeCountry] falls back to the roaming network
 * and then to the language when no SIM country answers, and those fallbacks
 * cannot be trusted to read a saved contact, so a lookup must send nothing
 * while this returns null (no SIM, roaming-only, or language fallback).
 */
fun clearLookupHomeCountry(context: Context): String? {
    val telephony = runCatching { context.getSystemService(TelephonyManager::class.java) }.getOrNull() ?: return null
    val simIso = runCatching { telephony.simCountryIso }.getOrNull()
    return simIso?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
}
