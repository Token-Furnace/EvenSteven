package org.evensteven.phone.messaging.attachwarn

import android.content.Context

/**
 * PROVIDER-REJECT slice D: the optional "don't warn again for this type" opt-out
 * (#757 TIER CORRECTION + L66). Persisted per type in prefs keyed to the row's
 * data stamp, data-driven off the row's optOutSupported flag. It suppresses the
 * unreliable-tier warning ONLY: the fails tier is NEVER auto-suppressed (checked
 * before every show, fails ignores it). The stamp is keyed to the row's numbers
 * and tier, so when they change the old opt-out no longer applies (L66 reset).
 */
fun attachwarnRowStamp(row: AttachRow): String = listOf(
    row.attempts.toString(), row.arrived.toString(), row.tier.toString(),
    row.firstDate ?: "", row.lastTested ?: "", row.statusesSeen.joinToString(","),
    row.evidenceRef ?: ""
).joinToString("|").hashCode().toString(16)

class AttachWarnOptOut(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("evensteven_attachwarn_prefs", Context.MODE_PRIVATE)

    private fun key(providerId: String, canonicalType: String, stamp: String): String =
        "optout_${providerId.lowercase()}_${canonicalType.lowercase()}_${stamp}"

    /** Row-data stamp: the opt-out is keyed to it, so a row whose numbers or tier
     * change (spec L66) gets a fresh key and the old opt-out no longer applies. */
    fun rowStamp(row: AttachRow): String = attachwarnRowStamp(row)

    fun optedOut(providerId: String, canonicalType: String, stamp: String): Boolean =
        prefs.getBoolean(key(providerId, canonicalType, stamp), false)

    fun setOptOut(providerId: String, canonicalType: String, stamp: String, on: Boolean) =
        prefs.edit().putBoolean(key(providerId, canonicalType, stamp), on).apply()
}
