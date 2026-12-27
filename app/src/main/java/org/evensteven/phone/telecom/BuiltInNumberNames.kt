package org.evensteven.phone.telecom

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.provider.SimPhonebookContract
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.canonicalFavoriteNumber
import org.evensteven.phone.data.lineId
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.routing.EmergencyNumberDetector

/**
 * Built-in caller-name source for cellular lines (issue #1381 slice 1),
 * wired into the Recents join and live cellular snapshots.
 *
 * Resolves a caller name from device-local built-in sources only:
 *   1. SIM/SDN phonebook entry name for that exact line's subscription.
 *   2. Voicemail match for that subscription -> voiceMailAlphaTag if non-blank,
 *      else R.string.history_voicemail.
 *   3. Platform emergency-number database -> R.string.history_emergency.
 *
 * Never touches the contacts provider, never writes, never dials, and never
 * hard-codes an emergency-number list (AndroidEmergencyDetector is the
 * predicate). Every Android/telephony/provider call is wrapped in [runCatching];
 * any failure yields an absent entry — [nameFor] never throws out. Missing
 * system services are treated as absent data (nullable service properties).
 *
 * Threading: [nameFor] performs no async dispatch itself; callers invoke it
 * off the main thread (the history refresh runs its lookups on IO, and the
 * live-call lookup runs on the lookup scope).
 */
internal class BuiltInNumberNames(private val context: Context) {

    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val resources = appContext.resources
    private val telecom: TelecomManager? =
        runCatching { appContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager }
            .getOrNull()
    private val phone: TelephonyManager? =
        runCatching { appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }
            .getOrNull()
    private val subscriptions: SubscriptionManager? =
        runCatching {
            appContext.getSystemService(SubscriptionManager::class.java) as? SubscriptionManager
        }.getOrNull()
    private val emergencyDetector: EmergencyNumberDetector = AndroidEmergencyDetector(appContext)

    private val lock = Any()

    /** Snapshot keyed by active subscription id; rebuilt only when the active set changes. */
    private var activeSubIds: Set<Int> = emptySet()
    private var snapshot: Map<Int, LineSnapshot> = emptyMap()
    /** Call-line identity -> subscription id, rebuilt together with [snapshot]. */
    private var lineIdToSubId: Map<CallLineId, Int> = emptyMap()

    /** One subscription's built-in name sources. */
    private data class LineSnapshot(
        val subId: Int,
        val voiceMailNumber: String?,
        val voiceMailAlphaTag: String?,
        val simEntries: Map<String, String>,
    )

    /** Name-bearing SIM elementary files (excludes FDN, which is for call restriction). */
    private val SIM_NAME_EF_TYPES = listOf(
        SimPhonebookContract.ElementaryFiles.EF_ADN,
        SimPhonebookContract.ElementaryFiles.EF_SDN,
    )

    /**
     * Resolves the built-in caller name for [number] on [lineId], or null when
     * no built-in source applies.
     *
     * Number matching is canonical-digit comparison via [canonicalFavoriteNumber];
     * voicemail short codes are compared trimmed-exact then digits-only.
     */
    fun nameFor(number: String, lineId: CallLineId?): String? = runCatching {
        if (number.isBlank()) return@runCatching null

        // A null line has no subscription: only the emergency predicate can
        // answer for it. SIM/SDN and voicemail are per-subscription data and
        // must never be read through the null path (no cross-subscription or
        // subscriptionless leak). The blank-number guard is above.
        if (lineId == null) {
            return@runCatching if (emergencyDetector.isEmergencyNumber(number)) {
                resources.getString(R.string.history_emergency)
            } else {
                null
            }
        }

        // Issue #1462: a SIP account's voicemail number names the call
        // "Voicemail" on that line only; a saved contact still wins (callers
        // gate on the contact source before asking here).
        if (lineId is CallLineId.Sip) {
            return@runCatching sipVoicemailWording(number, lineId.accountId)
        }

        synchronized(lock) { refreshIfNeeded() }
        val subId = lineIdToSubId[lineId] ?: return@runCatching null
        val entry = snapshot[subId] ?: return@runCatching null
        val key = canonicalFavoriteNumber(number)

        // (1) SIM / SDN entry name for this subscription.
        entry.simEntries[key]?.takeIf { it.isNotBlank() }?.let { return@runCatching it }

        // (2) Voicemail match for this subscription (trimmed-exact, then digits-only).
        val voiceMail = entry.voiceMailNumber?.trim().orEmpty()
        val inputTrimmed = number.trim()
        val inputDigits = inputTrimmed.filter { it in '0'..'9' }
        if (voiceMail.isNotEmpty()) {
            val exact = voiceMail == inputTrimmed
            val digits = inputDigits.isNotEmpty() &&
                voiceMail.filter { it in '0'..'9' } == inputDigits
            if (exact || digits) {
                val tag = entry.voiceMailAlphaTag?.trim().orEmpty()
                return@runCatching if (tag.isNotBlank()) tag else resources.getString(R.string.history_voicemail)
            }
        }

        // (3) Emergency number (platform predicate, no hard-coded list here).
        if (emergencyDetector.isEmergencyNumber(number)) {
            return@runCatching resources.getString(R.string.history_emergency)
        }

        return@runCatching null
    }.getOrNull()

    /**
     * Issue #1462: the account's stored voicemail number names the call
     * "Voicemail" on that SIP line only; empty number or no match = no wording.
     * Number matching mirrors the subscription voicemail rule: trimmed-exact,
     * then digits-only.
     */
    private fun sipVoicemailWording(number: String, accountId: String): String? = runCatching {
        val accounts =
            runCatching { EvenStevenApp.instance.sipAccountRepository.getAccounts() }.getOrNull()
                .orEmpty()
        val account = accounts.firstOrNull { it.id == accountId } ?: return@runCatching null
        val vm = account.voicemailNumber.trim()
        if (vm.isEmpty()) return@runCatching null
        val inputTrimmed = number.trim()
        val inputDigits = inputTrimmed.filter { it in '0'..'9' }
        val exact = vm == inputTrimmed
        val digits =
            inputDigits.isNotEmpty() && vm.filter { it in '0'..'9' } == inputDigits
        if (exact || digits) {
            return@runCatching resources.getString(R.string.history_voicemail)
        }
        null
    }.getOrNull()

    /** Rebuilds the snapshot when the active subscription set changed. Caller holds [lock]. */
    @SuppressLint("MissingPermission")
    private fun refreshIfNeeded() {
        val current = runCatching {
            subscriptions?.activeSubscriptionInfoList
                ?.mapNotNull { it?.subscriptionId }
                ?.toSet() ?: emptySet()
        }.getOrDefault(emptySet())
        if (current == activeSubIds) return
        val newLineIdToSubId = buildLineIdToSubId()
        val newSnapshot = current.associateWith { readLineSnapshot(it) }
        lineIdToSubId = newLineIdToSubId
        snapshot = newSnapshot
        activeSubIds = current
    }

    /** Maps every telecom call-capable handle to its subscription id (SimDiscovery pattern). */
    @SuppressLint("MissingPermission")
    private fun buildLineIdToSubId(): Map<CallLineId, Int> {
        val result = LinkedHashMap<CallLineId, Int>()
        val handles = runCatching { telecom?.callCapablePhoneAccounts }.getOrDefault(emptyList())
            .orEmpty()
        for (handle in handles) {
            val subId = runCatching { phone?.getSubscriptionId(handle) }.getOrNull() ?: continue
            result[handle.lineId()] = subId
        }
        return result
    }

    /** Reads voicemail + SIM/SDN entries for one subscription (provider access: rebuild only). */
    @SuppressLint("MissingPermission")
    private fun readLineSnapshot(subId: Int): LineSnapshot {
        val voiceMail = runCatching {
            phone?.createForSubscriptionId(subId)?.let { vm ->
                Pair(vm.getVoiceMailNumber(), vm.getVoiceMailAlphaTag())
            }
        }.getOrNull()
        return LineSnapshot(
            subId = subId,
            voiceMailNumber = voiceMail?.first,
            voiceMailAlphaTag = voiceMail?.second,
            simEntries = readSimEntries(subId),
        )
    }

    /** Reads name-bearing SIM elementary files for one subscription into a number -> name map. */
    @SuppressLint("MissingPermission")
    private fun readSimEntries(subId: Int): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (efType in SIM_NAME_EF_TYPES) {
            runCatching {
                val uri = SimPhonebookContract.SimRecords.getContentUri(subId, efType)
                resolver.query(
                    uri,
                    arrayOf(
                        SimPhonebookContract.SimRecords.NAME,
                        SimPhonebookContract.SimRecords.PHONE_NUMBER,
                    ),
                    null,
                    null,
                    null,
                ).use { cursor ->
                    if (cursor == null) return@use
                    val nameIdx = cursor.getColumnIndex(SimPhonebookContract.SimRecords.NAME)
                    val numberIdx = cursor.getColumnIndex(SimPhonebookContract.SimRecords.PHONE_NUMBER)
                    if (nameIdx < 0 || numberIdx < 0) return@use
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameIdx)?.trim().orEmpty()
                        val number = cursor.getString(numberIdx)?.trim().orEmpty()
                        if (name.isNotBlank() && number.isNotBlank()) {
                            map.putIfAbsent(canonicalFavoriteNumber(number), name)
                        }
                    }
                }
            }
        }
        return map
    }
}
