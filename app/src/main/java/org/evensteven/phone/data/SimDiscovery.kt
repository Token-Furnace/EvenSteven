package org.evensteven.phone.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Process
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.SimLineDescriptor

internal data class VoiceSubscription(val id: Int, val slot: Int, val label: String, val color: Int)

internal fun <T> matchSubscriptions(
    accounts: List<Pair<T, Int>>,
    active: List<VoiceSubscription>
): List<Pair<T, VoiceSubscription>> {
    val byId = active.filter { it.id >= 0 && it.id != Int.MAX_VALUE }
        .groupBy { it.id }
    val mapped = accounts.filter { it.second in byId }
    // Count before discarding duplicate rows so they cannot hide a conflicting mapping.
    val handleCounts = mapped.groupingBy { it.first }.eachCount()
    val handles = mapped.groupBy({ it.second }, { it.first })
    return handles.mapNotNull { (id, candidates) ->
        val account = candidates.singleOrNull() ?: return@mapNotNull null
        if (handleCounts[account] != 1) return@mapNotNull null
        val subscription = byId[id]?.singleOrNull() ?: return@mapNotNull null
        if (subscription.slot < 0) return@mapNotNull null
        account to subscription
    }.sortedBy { it.second.slot }
}

@SuppressLint("MissingPermission")
internal class SimDiscovery(private val context: Context) {
    private val telecom = context.getSystemService(TelecomManager::class.java)

    fun read(): List<BoundSimLine<PhoneAccountHandle>> {
        val handles = checkNotNull(telecom).callCapablePhoneAccounts.filter {
            it.userHandle == Process.myUserHandle() && it.componentName.packageName != context.packageName
        }
        if (Build.VERSION.SDK_INT < 30) return handles.mapNotNull(::readSimAccount)

        // Account metadata may require phone-number access. The handle mapping does not.
        val phone = checkNotNull(context.getSystemService(TelephonyManager::class.java))
        val subscriptions = checkNotNull(context.getSystemService(SubscriptionManager::class.java))
        val active = checkNotNull(subscriptions.activeSubscriptionInfoList)
            .filter { it.supportsVoice() }
            .map { VoiceSubscription(it.subscriptionId, it.simSlotIndex, it.displayName?.toString().orEmpty(), it.iconTint) }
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
        return matches.map { (handle, sim) ->
            BoundSimLine(SimLineDescriptor(handle.lineId(), sim.slot, sim.label, highlightColor = sim.color), handle, sim.id)
        }
    }

    private fun SubscriptionInfo.supportsVoice() =
        Build.VERSION.SDK_INT < 35 || SubscriptionManager.SERVICE_CAPABILITY_VOICE in serviceCapabilities

    // API 26–29 has no public subscription lookup by handle. Never infer a slot from list order.
    private fun readSimAccount(handle: PhoneAccountHandle): BoundSimLine<PhoneAccountHandle>? {
        val account = telecom?.getPhoneAccount(handle) ?: return null
        if (!account.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) ||
            account.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED) ||
            !account.isEnabled || !account.supportsUriScheme(PhoneAccount.SCHEME_TEL)
        ) return null
        val line = SimLineDescriptor(handle.lineId(), -1, account.label?.toString().orEmpty(), highlightColor = account.highlightColor)
        return BoundSimLine(line, handle)
    }
}

internal fun PhoneAccountHandle.lineId() = CallLineId.Sim(
    packageName = componentName.packageName,
    componentClassName = componentName.className,
    handleId = id,
    userId = userIdFromHandleString(userHandle.toString())
)
