package org.evensteven.phone.service

/**
 * #449: one-shot latch that defers the cellular-leg toggle of a cross-transport
 * swap until the SIP hold is confirmed.
 *
 * The coordinator issues the SIP hold first and touches the cellular leg only
 * after the hold confirms. An engine may confirm reentrantly inside the
 * synchronous `setHold` call (#57), or asynchronously later; both routes funnel
 * through [onHoldConfirmed]. The latch is armed *before* the hold is issued and
 * is cleared *before* toggling, so the cellular leg flips exactly once no
 * matter which route confirms first or how often the signal repeats.
 *
 * The latch is scoped to the SIP leg it waits on: a hold timeout ([onHoldExpired])
 * or call end ([onCallEnded]) for any other leg leaves the swap armed.
 */
internal class CrossTransportSwapLatch(private val toggleCellular: () -> Unit) {

    private var waitingOnSipCallId: String? = null

    /** True while a swap is waiting for its SIP hold confirmation. */
    val isWaiting: Boolean get() = waitingOnSipCallId != null

    /**
     * Issues the SIP hold that gates the cellular toggle and returns the
     * engine result. The latch is armed BEFORE [issueHold] runs: a confirmation
     * delivered reentrantly from inside that call is honored instead of lost
     * (a later arm would be too late and stall the swap). A refused hold leaves
     * nothing armed.
     */
    fun requestHold(sipCallId: String, issueHold: () -> Boolean): Boolean {
        waitingOnSipCallId = sipCallId
        val accepted = issueHold()
        if (!accepted) waitingOnSipCallId = null
        return accepted
    }

    /**
     * Drains the latch on a confirmed local hold/resume for [sipCallId].
     * Only a confirmed hold flips the cellular leg; a confirmed resume aborts
     * the swap without touching it.
     */
    fun onHoldConfirmed(sipCallId: String, hold: Boolean) {
        if (waitingOnSipCallId != sipCallId) return
        waitingOnSipCallId = null
        if (UnifiedCallActionPlanner.CrossTransportSwapPolicy.afterSipHoldSignal(hold) ==
            UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR
        ) {
            toggleCellular()
        }
    }

    /** The gating hold request expired: cancel only this swap. */
    fun onHoldExpired(sipCallId: String) {
        if (waitingOnSipCallId == sipCallId) waitingOnSipCallId = null
    }

    /** The gating SIP leg ended: no confirmation can arrive for it any more. */
    fun onCallEnded(sipCallId: String) = onHoldExpired(sipCallId)
}
