package org.evensteven.phone.routing

import android.content.Context
import android.telephony.TelephonyManager
import android.telephony.emergency.EmergencyNumber

/**
 * Uses Android's carrier/country-aware TelephonyManager emergency number database
 * with a conservative fallback set only when the platform cannot answer at all.
 *
 * Authority order (#1362):
 * 1. Platform isEmergencyNumber() == true -> emergency.
 * 2. Platform country/carrier emergency-number list is available and non-empty ->
 *    authoritative for BOTH positives and negatives (a number absent from the list is
 *    not treated as emergency here, so PBX extensions like 101-104 can dial over SIP in
 *    countries that do not use them for emergencies).
 * 3. Only when the platform cannot answer authoritatively (list unavailable/empty, which
 *    includes the no-SIM/airplane case where isEmergencyNumber returns false or throws)
 *    fall back to the conservative hardcoded safety net. This keeps 112/911/999/000/110/
 *    118/119 working when the platform cannot answer, while never misclassifying USSD
 *    codes like *101# (pure-digit guard).
 */
class AndroidEmergencyDetector internal constructor(
    private val platform: PlatformEmergencyLookup
) : EmergencyNumberDetector {

    /**
     * Narrow platform seam so the decision logic is plain-JUnit testable without
     * Robolectric/Android framework. Production uses [TelephonyManagerLookup].
     */
    internal interface PlatformEmergencyLookup {
        /**
         * @return true if platform reports emergency, false if not, null if the platform
         * could not answer (exception / unavailable).
         */
        fun isEmergencyNumber(number: String): Boolean?

        /**
         * @return non-empty set of emergency number strings from the country/carrier list,
         * or null when the list is unavailable or empty. When non-null, this is authoritative.
         */
        fun emergencyNumbersOrNull(): Set<String>?
    }

    constructor(context: Context) : this(TelephonyManagerLookup(context))

    override fun isEmergencyNumber(normalizedNumber: String): Boolean {
        val clean = CallRouter.normalizeUnicodeDigits(normalizedNumber).trim()
        if (clean.isEmpty()) return false

        // 1. Platform true -> emergency (authoritative positive).
        val platformPositive = platform.isEmergencyNumber(clean)
        if (platformPositive == true) return true

        // 2. Platform list available and non-empty -> authoritative for positives/negatives.
        //    If the number is in the list it is an emergency; if it is not, it is not
        //    (e.g. 101-104 absent from the country's list => not emergency => SIP is allowed).
        val listNumbers = platform.emergencyNumbersOrNull()
        if (listNumbers != null) {
            return clean in listNumbers
        }

        // 3. Platform cannot answer authoritatively: list unavailable/empty (and the
        //    isEmergencyNumber signal was not a positive). This covers the no-SIM/airplane
        //    case where isEmergencyNumber returns false or throws and no list is available.
        //    Keep the conservative hardcoded safety net. Never weaken 112/911/999/000/110/
        //    118/119 fallback when the platform cannot answer.
        if (clean.any { it !in '0'..'9' }) return false
        return clean in WELL_KNOWN_EMERGENCY_NUMBERS
    }

    private class TelephonyManagerLookup(context: Context) : PlatformEmergencyLookup {
        private val telephonyManager: TelephonyManager? =
            context.applicationContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

        override fun isEmergencyNumber(number: String): Boolean? {
            val tm = telephonyManager ?: return null
            return runCatching {
                // minSdk 33 (#851): TelephonyManager.isEmergencyNumber is API 29+.
                tm.isEmergencyNumber(number)
            }.getOrNull()
        }

        override fun emergencyNumbersOrNull(): Set<String>? {
            val tm = telephonyManager ?: return null
            val numbers = runCatching {
                // API 29+ (minSdk 33, compileSdk 36). Authoritative country/carrier list.
                val map: Map<Int, List<EmergencyNumber>> = tm.emergencyNumberList ?: return null
                map.values.flatten().mapTo(linkedSetOf()) { it.number }
            }.getOrNull() ?: return null
            return numbers.ifEmpty { null }
        }
    }

    companion object {
        /**
         * Conservative safety net used ONLY when the platform cannot answer at all
         * (no authoritative list, no positive platform answer). Pure digits only.
         */
        internal val WELL_KNOWN_EMERGENCY_NUMBERS = setOf(
            "112", "911", "999", "000", "110", "118", "119",
            "101", "102", "103", "104"
        )
    }
}
