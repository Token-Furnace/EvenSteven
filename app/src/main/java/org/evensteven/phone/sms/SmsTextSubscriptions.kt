package org.evensteven.phone.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.model.CallLineId
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.evensteven.smsprovider.SmsTextSubscription
import org.evensteven.smsprovider.SmsTextSubscriptionChoice
import org.evensteven.phone.model.SimLineDescriptor

/** Active SMS-capable SIM subscriptions. A failed or unreadable lookup fails closed to null. */
fun activeTextSubscriptions(context: Context): List<SmsTextSubscription>? {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return null
    }
    return runCatching {
        SubscriptionManager.from(context)?.activeSubscriptionInfoList
            ?.map {
                SmsTextSubscription(
                    subscriptionId = it.subscriptionId,
                    slotIndex = it.simSlotIndex,
                    label = it.displayName?.toString().orEmpty(),
                )
            }
    }.getOrNull()
}

/** Candidates for texting come from active subscriptions, not from the call/Telecom inventory. */
fun textSimCandidates(context: Context): List<SmsSubscriptionCandidate> =
    SmsTextSubscriptionChoice.candidates(activeTextSubscriptions(context.applicationContext))

/**
 * Decide which SIM may carry a text. [requested] wins. Otherwise the app-selected
 * SIM is used only when it names an active subscription. If the selected line is a
 * SIM but we cannot name its subscription, the result is a visible choice/error,
 * never a silent send on another SIM.
 */
fun decideTextSim(
    context: Context,
    simInventory: SimInventory,
    selectedLineId: CallLineId?,
    requested: Int?,
    roleReadyNow: Boolean,
): SmsSubscriptionEligibilityDecision {
    val active = activeTextSubscriptions(context.applicationContext)
    val selectedBinding = (selectedLineId as? CallLineId.Sim)
        ?.let { id -> simInventory.bindings.firstOrNull { it.descriptor.id == id } }
    val selectedSub = selectedBinding?.subscriptionId?.takeIf { it >= 0 }
    val selectedIsUnresolvedSim = selectedLineId is CallLineId.Sim && selectedSub == null
    return SmsTextSubscriptionChoice.decide(
        active = active,
        requested = requested,
        selected = selectedSub,
        selectedIsUnresolvedSim = selectedIsUnresolvedSim,
        roleReadyNow = roleReadyNow,
    )
}
