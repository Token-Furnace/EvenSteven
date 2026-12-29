package org.evensteven.phone.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.ServiceState
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.VoiceSubscription
import org.evensteven.phone.model.matchSubscriptions

private const val SIM_DISCOVERY_TAG = "SimDiscovery"

internal data class SimDiscoveryResult(
    val lines: List<BoundSimLine<PhoneAccountHandle>>,
    val metadataError: String?,
    /** True only when Android explicitly denied getPhoneAccount metadata access. */
    val androidRefusedRead: Boolean = false,
    /** Exactly what Android returned for the refusal, null when it returned none. */
    val refusalError: String? = null,
)

/**
 * First-refusal selection: the first SecurityException's message wins even
 * when it is null; a later non-null refusal never replaces it.
 */
internal fun firstRefusalMessage(selected: Boolean, current: String?, exception: SecurityException?): Pair<Boolean, String?> =
    if (exception == null || selected) selected to current else true to exception.message

internal fun <T> voiceSubscriptions(
    active: List<T>?,
    supportsVoice: (T) -> Boolean,
): List<T> = checkNotNull(active).filter(supportsVoice)

internal fun simDiscoveryStatus(lineCount: Int, metadataError: String?): SimStatus = when {
    lineCount > 0 -> SimStatus.READY
    metadataError != null -> SimStatus.UNAVAILABLE
    else -> SimStatus.EMPTY
}

@SuppressLint("MissingPermission")
internal class SimDiscovery(
    private val context: Context,
    private val telecom: TelecomManager? = context.getSystemService(TelecomManager::class.java),
    private val phone: TelephonyManager? = context.getSystemService(TelephonyManager::class.java),
    private val subscriptions: SubscriptionManager? = context.getSystemService(SubscriptionManager::class.java),
) {
    fun read(): SimDiscoveryResult {
        val counts = ExclusionCounts()
        val allHandles = checkNotNull(telecom).callCapablePhoneAccounts
        for (handle in allHandles) {
            if (handle.componentName.packageName == context.packageName) {
                counts.record(SimEligibilityDecision.REJECT_OWN_PACKAGE, handle)
            }
        }
        val handles = allHandles.filter {
            it.userHandle == Process.myUserHandle() && it.componentName.packageName != context.packageName
        }

        // Account metadata may require phone-number access. The handle mapping does not.
        val phone = checkNotNull(phone)
        val subscriptions = checkNotNull(subscriptions)
        val voice = voiceSubscriptions(subscriptions.activeSubscriptionInfoList) { it.supportsVoice() }
        val active = voice
            .map { VoiceSubscription(it.subscriptionId, it.simSlotIndex, it.displayName?.toString().orEmpty(), it.iconTint) }
        val airplaneOn = airplaneModeOn()
        val mapped = handles.mapNotNull { handle ->
            try {
                handle to phone.getSubscriptionId(handle)
            } catch (_: SecurityException) {
                null
            }
        }
        if (handles.isNotEmpty() && mapped.isEmpty()) throw SecurityException()
        val matches = matchSubscriptions(mapped, active)
        check(active.isEmpty() || matches.isNotEmpty())
        var metadataError: String? = null
        var androidRefusedRead = false
        var refusalSelected = false
        var refusalMessage: String? = null
        val eligible = matches.mapNotNull { (handle, sim) ->
            val accountResult = runCatching { telecom?.getPhoneAccount(handle) }
            val account = accountResult.getOrNull()
            if (accountResult.isFailure && metadataError == null) {
                metadataError = accountResult.exceptionOrNull()?.message
                    ?: accountResult.exceptionOrNull()?.javaClass?.name
            }
            if (accountResult.exceptionOrNull() is SecurityException) {
                androidRefusedRead = true
                // The refusal reason stays bound to its own exception: exactly
                // what Android returned for the FIRST refusal, null when it
                // returned none. "selected" is tracked separately from the
                // nullable message so a later non-null refusal cannot replace
                // an earlier null one.
                val kept = firstRefusalMessage(refusalSelected, refusalMessage,
                    accountResult.exceptionOrNull() as? SecurityException)
                refusalSelected = kept.first
                refusalMessage = kept.second
            }
            // Fail-closed on absent/unreadable metadata (#27 residual): the
            // subscription mapping above proves a voice subscription, but not
            // enabled / tel / not-self-managed, so an unverifiable handle is
            // dropped (counted as a metadata failure) rather than kept
            // selectable. Matches always re-read on resume/dial refresh, so a
            // transient failure self-heals on the next read. The remaining
            // descriptor fields are placeholders when account is null; the
            // predicate rejects on metadataPresent before consulting them.
            val decision = eligibilityOf(
                SimDescriptor(
                    subscriptionId = sim.id,
                    capabilities = account?.capabilities ?: 0,
                    selfManaged = account?.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED) ?: false,
                    enabled = account?.isEnabled ?: false,
                    supportsTel = account?.supportsUriScheme(PhoneAccount.SCHEME_TEL) ?: false,
                    ownPackage = handle.componentName.packageName == context.packageName,
                    metadataPresent = account != null,
                ),
            )
            if (decision == SimEligibilityDecision.ELIGIBLE) {
                handle to sim
            } else if (decision == SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE) {
                counts.metadataFailures++
                if (metadataError == null) metadataError = "Phone account metadata unavailable"
                null
            } else {
                counts.record(decision, handle)
                null
            }
        }
        val lines = eligible.map { (handle, sim) ->
            BoundSimLine(
                SimLineDescriptor(
                    handle.lineId(),
                    sim.slot,
                    sim.label,
                    highlightColor = sim.color,
                    serviceState = readServiceState(phone, sim.id, airplaneOn),
                    homeCountry = voice.singleOrNull { it.subscriptionId == sim.id }?.countryIso
                        ?.uppercase()?.takeIf { it.length == 2 },
                ),
                handle,
                sim.id
            )
        }
        counts.logIfAny()
        return SimDiscoveryResult(lines, metadataError, androidRefusedRead, refusalMessage)
    }

    private fun airplaneModeOn(): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun readServiceState(
        phone: TelephonyManager,
        subscriptionId: Int,
        airplaneOn: Boolean
    ): SimServiceState = simServiceState(airplaneOn, subscriptionId) { id ->
        // The int of getServiceState(int) is a location level, not a SIM: always
        // ask a per-subscription manager.
        val sim = phone.createForSubscriptionId(id)
        if (Build.VERSION.SDK_INT >= 33) {
            sim.getServiceState(TelephonyManager.INCLUDE_LOCATION_DATA_NONE)?.state
        } else {
            sim.serviceState?.state
        }
    }

    private fun SubscriptionInfo.supportsVoice() =
        Build.VERSION.SDK_INT < 35 || SubscriptionManager.SERVICE_CAPABILITY_VOICE in serviceCapabilities
}

/**
 * One SIM's service state. A refused read (no location permission) is UNKNOWN,
 * which leaves the call button enabled.
 */
internal fun simServiceState(
    airplaneOn: Boolean,
    subscriptionId: Int,
    stateOf: (subscriptionId: Int) -> Int?
): SimServiceState {
    if (airplaneOn) return SimServiceState.AIRPLANE_MODE
    return when (runCatching { stateOf(subscriptionId) }.getOrNull()) {
        ServiceState.STATE_IN_SERVICE -> SimServiceState.IN_SERVICE
        ServiceState.STATE_OUT_OF_SERVICE,
        ServiceState.STATE_EMERGENCY_ONLY,
        ServiceState.STATE_POWER_OFF -> SimServiceState.OUT_OF_SERVICE
        else -> SimServiceState.UNKNOWN
    }
}

internal fun PhoneAccountHandle.lineId() = CallLineId.Sim(
    packageName = componentName.packageName,
    componentClassName = componentName.className,
    handleId = id,
    userId = userIdFromHandleString(userHandle.toString())
)

/**
 * Per-read() exclusion attribution: decision counts, metadata-failure count,
 * and package/class for own-package rejections only. Never logs phone
 * numbers, subscription/handle ids, or labels. At most one line per read(),
 * and none when nothing was excluded or failed.
 */
private class ExclusionCounts {
    private val byDecision = mutableMapOf<SimEligibilityDecision, Int>()
    private val ownPackages = linkedSetOf<String>()
    var metadataFailures = 0

    fun record(decision: SimEligibilityDecision, handle: PhoneAccountHandle) {
        byDecision[decision] = (byDecision[decision] ?: 0) + 1
        if (decision == SimEligibilityDecision.REJECT_OWN_PACKAGE) {
            ownPackages += "${handle.componentName.packageName}/${handle.componentName.className}"
        }
    }

    fun logIfAny() {
        if (byDecision.isEmpty() && metadataFailures == 0) return
        val parts = byDecision.entries.sortedBy { it.key.ordinal }
            .map { "${it.key.name}=${it.value}" }
            .toMutableList()
        parts += "METADATA_FAILURE=$metadataFailures"
        if (ownPackages.isNotEmpty()) parts += "own_packages=${ownPackages.joinToString(",")}"
        Log.i(SIM_DISCOVERY_TAG, "sim exclusions: ${parts.joinToString(" ")}")
    }
}
