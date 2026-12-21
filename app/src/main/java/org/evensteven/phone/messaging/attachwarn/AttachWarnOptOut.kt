package org.evensteven.phone.messaging.attachwarn

import android.content.Context

/**
 * PROVIDER-REJECT slice D: the optional "don't warn again for this type" opt-out
 * (#757 TIER CORRECTION). Persisted per type in prefs, data-driven off the row's
 * optOutSupported flag. It suppresses the unreliable-tier warning ONLY: the fails
 * tier is NEVER auto-suppressed (checked before every show, fails ignores it).
 */
class AttachWarnOptOut(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("evensteven_attachwarn_prefs", Context.MODE_PRIVATE)

    private fun key(providerId: String, canonicalType: String): String =
        "optout_${providerId.lowercase()}_${canonicalType.lowercase()}"

    fun optedOut(providerId: String, canonicalType: String): Boolean =
        prefs.getBoolean(key(providerId, canonicalType), false)

    fun setOptOut(providerId: String, canonicalType: String, on: Boolean) =
        prefs.edit().putBoolean(key(providerId, canonicalType), on).apply()
}
