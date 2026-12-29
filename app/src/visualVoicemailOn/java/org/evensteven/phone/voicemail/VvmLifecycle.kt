package org.evensteven.phone.voicemail

/** Observable surface of the VVM component lifecycle; tests record every call. */
interface VvmLifecycleSink {
    fun setComponents(enabled: Boolean)
    fun setFilter(subId: Int, activationNumber: String)
    fun clearFilter(subId: Int)
    fun sendActivation(subId: Int, activationNumber: String, text: String)
}

/**
 * Pure dispatch of the VVM component lifecycle: reconcile the components and the framework filter
 * from the persisted opt-in and the current role without resending the activation text; opt-out
 * and role loss disable and clear. The normal manual activation is the positive control that
 * shows the sink observes a send.
 */
fun reconcileLifecycle(
    sink: VvmLifecycleSink,
    phase: VoicemailPhase,
    roleHeld: Boolean,
    sim: Pair<Int, VoicemailCarrier>?,
    subscriptionId: Int,
) {
    val on = phase != VoicemailPhase.OFF && roleHeld
    sink.setComponents(on)
    if (on) {
        sim?.let { sink.setFilter(it.first, it.second.activationNumber) }
    } else if (subscriptionId >= 0) {
        sink.clearFilter(subscriptionId)
    }
}

fun manualActivation(
    sink: VvmLifecycleSink,
    subId: Int,
    carrier: VoicemailCarrier,
) {
    sink.setComponents(true)
    sink.setFilter(subId, carrier.activationNumber)
    sink.sendActivation(subId, carrier.activationNumber, carrier.activationText)
}

internal enum class RetryIssue { STALE, NOT_DEFAULT, SIM_UNAVAILABLE, AMBIGUOUS }

/** A retry must never adopt the first available SIM or replace a newer setup. */
internal fun retryActivation(
    reviewed: VoicemailState,
    current: VoicemailState,
    roleHeld: Boolean,
    sims: List<Pair<Int, VoicemailCarrier>>,
    activate: (Int, VoicemailCarrier) -> Unit,
): RetryIssue? {
    if (current != reviewed || current.syncing ||
        !(current.phase == VoicemailPhase.WAITING_FOR_CARRIER ||
            (current.phase == VoicemailPhase.READY && current.problem == VoicemailProblem.LOGIN_REFUSED))
    ) return RetryIssue.STALE
    if (!roleHeld) return RetryIssue.NOT_DEFAULT
    val subId = current.subscriptionId
    if (subId < 0 || sims.none { it.first == subId }) return RetryIssue.SIM_UNAVAILABLE
    // CarrierDataTextReceiver cannot distinguish replies from two supported lines.
    if (sims.size != 1) return RetryIssue.AMBIGUOUS
    activate(subId, sims.single().second)
    return null
}

/** The first setup, on the SIM the user reviewed or not at all; a second tap finds the phase changed. */
internal fun firstActivation(
    reviewed: Int,
    phase: VoicemailPhase,
    sims: List<Pair<Int, VoicemailCarrier>>,
    activate: (Int, VoicemailCarrier) -> Unit,
) {
    if (phase != VoicemailPhase.OFF) return
    sims.firstOrNull { it.first == reviewed }?.let { (subId, carrier) -> activate(subId, carrier) }
}
