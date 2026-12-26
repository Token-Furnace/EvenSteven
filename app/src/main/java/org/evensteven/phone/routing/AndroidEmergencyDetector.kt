package org.evensteven.phone.routing

import android.content.Context
import android.telephony.TelephonyManager

/**
 * Uses Android's carrier/country-aware TelephonyManager emergency number database
 * with a conservative fallback set for SIM-less or legacy devices.
 */
class AndroidEmergencyDetector(context: Context) : EmergencyNumberDetector {

    private val telephonyManager =
        context.applicationContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    override fun isEmergencyNumber(normalizedNumber: String): Boolean {
        val clean = CallRouter.normalizeUnicodeDigits(normalizedNumber).trim()
        if (clean.isEmpty()) return false

        val systemResult = runCatching {
            // minSdk 33 (#851): TelephonyManager.isEmergencyNumber is API 29+.
            telephonyManager?.isEmergencyNumber(clean) == true
        }.getOrDefault(false)

        if (systemResult) return true

        // Fallback safety net if TelephonyManager returns false (e.g. airplane/no-SIM state).
        // Strictly match pure ASCII digit strings so USSD codes like *101# or *102# are NEVER misclassified.
        if (clean.any { it !in '0'..'9' }) return false
        return clean in WELL_KNOWN_EMERGENCY_NUMBERS
    }

    companion object {
        private val WELL_KNOWN_EMERGENCY_NUMBERS = setOf(
            "112", "911", "999", "000", "110", "118", "119",
            "101", "102", "103", "104"
        )
    }
}
