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
