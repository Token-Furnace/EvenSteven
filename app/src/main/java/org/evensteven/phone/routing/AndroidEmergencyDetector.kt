package org.evensteven.phone.routing

import android.content.Context
import android.telephony.TelephonyManager
import android.telephony.emergency.EmergencyNumber
import android.util.Log

/**
 * Uses Android's carrier/country-aware TelephonyManager emergency number database
 * with a conservative fallback set only when the platform cannot answer at all.
 *
 * Authority order (#1362, bounded by independent safety review):
 * 1. Platform isEmergencyNumber() == true -> emergency.
 * 2. Platform country/carrier emergency-number list contains the number -> emergency
 *    (list membership is authoritative for positives only).
 * 3. Universal safety net: 112/911/999/000/110/118/119 stay emergency exactly as before
 *    whenever the platform did not say true. List absence must NEVER un-emergency them:
 *    the platform list degrades to a legacy {"112","911"} (SIM present, no radio
 *    indication/boot race, empty country DB), and treating that as authoritative would
 *    silently dial genuine emergencies over SIP.
 * 4. Platform definitively answered false AND the list is available/non-empty and omits
 *    the number -> not emergency here (the #1362 core). 101-104 keep platform/list
 *    authority both ways: omitted -> SIP allowed; listed -> emergency.
 * 5. Otherwise (platform cannot answer: null/unavailable, or list unavailable/empty) ->
 *    conservative hardcoded safety net. 101-104 stay emergency fail-closed in this tier,
 *    and USSD codes like *101# are never misclassified (pure-digit guard).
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
         * or null when the list is unavailable or empty. When non-null, membership is
         * authoritative for positives only; absence is bounded by the universal safety net.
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

        // 2. Platform list available and non-empty -> authoritative for positives only.
        //    Membership is emergency; absence alone is NOT a negative verdict (see 3/4).
        val listNumbers = platform.emergencyNumbersOrNull()
        if (listNumbers != null && clean in listNumbers) return true

        // 3. Universal safety net: never un-emergency 112/911/999/000/110/118/119 by
        //    list absence. The platform list can degrade to a legacy {"112","911"}
        //    (SIM present, no radio indication, empty country DB), so absence of a
        //    universal number proves nothing. Baseline parity preserved.
        if (clean in WELL_KNOWN_UNIVERSAL_EMERGENCY_NUMBERS) return true

        // 4. Platform definitively answered false (not null) AND the list is available
        //    and omits the number -> not emergency here. This is the #1362 core: PBX
        //    extensions like 101-104 can dial over SIP in countries that do not use
        //    them for emergencies. Null (cannot answer) is excluded: see tier 5.
        if (platformPositive == false && listNumbers != null) return false

        // 5. Platform cannot answer authoritatively: platform null (throw/unavailable),
        //    or list unavailable/empty. Cover the no-SIM/airplane case where
        //    isEmergencyNumber returns false or throws and no list is available.
        //    Keep the conservative hardcoded safety net (101-104 fail-closed here).
        if (clean.any { it !in '0'..'9' }) return false
        return clean in WELL_KNOWN_EMERGENCY_NUMBERS
    }

    /** One platform-list read for a history-name batch; live callers use the method above. */
    internal fun emergencyNumbersSnapshot(): Set<String>? = runCatching {
        platform.emergencyNumbersOrNull()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** Batch equivalent of [isEmergencyNumber] using the captured list and one cached answer. */
    internal fun isEmergencyNumberFromSnapshot(
        normalizedNumber: String,
        listNumbers: Set<String>?,
        platformAnswer: Boolean?
    ): Boolean {
        val clean = CallRouter.normalizeUnicodeDigits(normalizedNumber).trim()
        if (clean.isEmpty()) return false
        if (platformAnswer == true) return true
        if (listNumbers != null && clean in listNumbers) return true
        if (clean in WELL_KNOWN_UNIVERSAL_EMERGENCY_NUMBERS) return true
        if (platformAnswer == false && listNumbers != null) return false
        if (clean.any { it !in '0'..'9' }) return false
        return clean in WELL_KNOWN_EMERGENCY_NUMBERS
    }

    /** One uncached platform verdict for each distinct history number. */
    internal fun platformEmergencyAnswer(number: String): Boolean? = runCatching {
        platform.isEmergencyNumber(CallRouter.normalizeUnicodeDigits(number).trim())
    }.getOrNull()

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
            // API 29+ (minSdk 33, compileSdk 36). Country/carrier list; positive authority.
            // getEmergencyNumberList() requires READ_PHONE_STATE (or carrier privileges)
            // and throws SecurityException when denied/revoked. Handle explicitly
            // (lint MissingPermission): fail closed to null -> conservative safety net,
            // and log so the #1362 fix cannot silently degrade to baseline behavior.
            val numbers = try {
                val map: Map<Int, List<EmergencyNumber>> = tm.emergencyNumberList ?: return null
                map.values.flatten().mapTo(linkedSetOf()) { it.number }
            } catch (e: SecurityException) {
                Log.w(TAG, "emergencyNumberList denied (READ_PHONE_STATE?) - using conservative fallback", e)
                return null
            } catch (e: Exception) {
                return null
            }
            return numbers.ifEmpty { null }
        }
    }

    companion object {
        private const val TAG = "AndroidEmergencyDetector"

        /**
         * Universal emergencies that must never be un-emergency'd by platform-list
         * absence (baseline parity): 112/911/999/000/110/118/119.
         */
        internal val WELL_KNOWN_UNIVERSAL_EMERGENCY_NUMBERS = setOf(
            "112", "911", "999", "000", "110", "118", "119"
        )

        /**
         * Conservative safety net used ONLY when the platform cannot answer at all
         * (no list positive, no definitively-false platform answer). Pure digits only.
         * Includes 101-104, which stay fail-closed emergency in this tier.
         */
        internal val WELL_KNOWN_EMERGENCY_NUMBERS = setOf(
            "112", "911", "999", "000", "110", "118", "119",
            "101", "102", "103", "104",
            // Brazil: 190 Polícia Militar (police), 192 SAMU (medical), 193 Corpo de
            // Bombeiros (fire). Sources: gov.br/mcom "Emergência: você sabe para quem
            // ligar"; Anatel gov.br SUP page. Cited per number.
            "190", "192", "193",
            // New Zealand: 111 (police, fire, ambulance). Sources: New Zealand Police
            // police.govt.nz/call-111; Immigration NZ emergency-services page. Cited per
            // number.
            "111"
        )
    }
}
