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

@SuppressLint("MissingPermission")
internal class SimDiscovery(private val context: Context) {
    private val telecom = context.getSystemService(TelecomManager::class.java)

    fun read(): List<BoundSimLine<PhoneAccountHandle>> {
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
        if (Build.VERSION.SDK_INT < 30) {
            val legacy = handles.mapNotNull { handle -> readSimAccount(handle, counts) }
            counts.logIfAny()
            return legacy
        }

        // Account metadata may require phone-number access. The handle mapping does not.
        val phone = checkNotNull(context.getSystemService(TelephonyManager::class.java))
        val subscriptions = checkNotNull(context.getSystemService(SubscriptionManager::class.java))
        val active = checkNotNull(subscriptions.activeSubscriptionInfoList)
            .filter { it.supportsVoice() }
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
        val eligible = matches.mapNotNull { (handle, sim) ->
            val account = runCatching { telecom?.getPhoneAccount(handle) }.getOrNull()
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
                legacyApi = false,
            )
            if (decision == SimEligibilityDecision.ELIGIBLE) {
                handle to sim
            } else if (decision == SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE) {
                counts.metadataFailures++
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
                    serviceState = readServiceState(phone, sim.id, airplaneOn)
                ),
                handle,
                sim.id
            )
        }
        counts.logIfAny()
        return lines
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

    // API 26–29 has no public subscription lookup by handle. Never infer a slot from list order.
    private fun readSimAccount(
        handle: PhoneAccountHandle,
        counts: ExclusionCounts,
    ): BoundSimLine<PhoneAccountHandle>? {
        val account = telecom?.getPhoneAccount(handle)
        if (account == null) {
            // Unchanged legacy behavior: unreadable metadata means no line (counted only).
            counts.metadataFailures++
            return null
        }
        val decision = eligibilityOf(
            SimDescriptor(
                subscriptionId = null,
                capabilities = account.capabilities,
                selfManaged = account.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED),
                enabled = account.isEnabled,
                supportsTel = account.supportsUriScheme(PhoneAccount.SCHEME_TEL),
                ownPackage = handle.componentName.packageName == context.packageName,
            ),
            legacyApi = true,
        )
        if (decision != SimEligibilityDecision.ELIGIBLE) {
            counts.record(decision, handle)
            return null
        }
        val line = SimLineDescriptor(handle.lineId(), -1, account.label?.toString().orEmpty(), highlightColor = account.highlightColor)
        return BoundSimLine(line, handle)
    }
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
