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

/** A SIM the user can pick for a text: the call inventory's own line, or one made from the subscription. */
data class TextSimLine(val subscriptionId: Int, val descriptor: SimLineDescriptor)

/**
 * SIM lines for the text screens: the lines the call inventory can name, then every active
 * SIM it does not have. Without the phone role it may miss one SIM or all of them.
 */
fun textSimLines(context: Context, simInventory: SimInventory): List<TextSimLine> {
    val known = simInventory.bindings.mapNotNull { binding ->
        binding.subscriptionId?.takeIf { it >= 0 }?.let { TextSimLine(it, binding.descriptor) }
    }
    val knownIds = known.map { it.subscriptionId }.toSet()
    val others = activeTextSubscriptions(context.applicationContext).orEmpty()
        .filter { it.subscriptionId >= 0 && it.subscriptionId !in knownIds }
        .map { sub ->
            TextSimLine(
                sub.subscriptionId,
                SimLineDescriptor(
                    // Only a key for the picker; never handed to Telecom.
                    id = CallLineId.Sim(
                        packageName = "sms-choice",
                        componentClassName = "sub",
                        handleId = sub.subscriptionId.toString(),
                        userId = 0,
                    ),
                    slotIndex = sub.slotIndex,
                    systemLabel = sub.label,
                ),
            )
        }
    return (known + others).distinctBy { it.subscriptionId }
}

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
    var selectedSub = selectedBinding?.subscriptionId?.takeIf { it >= 0 }
    var selectedIsUnresolvedSim = selectedLineId is CallLineId.Sim && selectedSub == null
    if (selectedIsUnresolvedSim) {
        // The picker can offer SIMs the call inventory cannot name (textSimLines
        // synthetic "sms-choice" lines): resolve their handle id instead of
        // failing the selection as unresolvable (#1299 review note 1).
        val synthetic = (selectedLineId as? CallLineId.Sim)?.takeIf {
            it.packageName == "sms-choice" && it.componentClassName == "sub"
        }
        val syntheticId = synthetic?.handleId?.toIntOrNull()?.takeIf { it >= 0 }
        if (syntheticId != null) {
            selectedSub = syntheticId
            selectedIsUnresolvedSim = false
        }
    }
    return SmsTextSubscriptionChoice.decide(
        active = active,
        requested = requested,
        selected = selectedSub,
        selectedIsUnresolvedSim = selectedIsUnresolvedSim,
        roleReadyNow = roleReadyNow,
    )
}
