package org.evensteven.smsprovider

/**
 * Pure choice for which SIM may carry a text (SMS/MMS) when the app is
 * default SMS but not default phone. Candidates come from the active
 * subscriptions, not from the call/Telecom inventory.
 */
data class SmsTextSubscription(
    val subscriptionId: Int,
    val slotIndex: Int,
    val label: String = "",
)

object SmsTextSubscriptionChoice {
    /** Active subscriptions become text candidates. A null/failed lookup gives no candidates. */
    fun candidates(active: List<SmsTextSubscription>?): List<SmsSubscriptionCandidate> =
        (active.orEmpty())
            .filter { it.subscriptionId >= 0 }
            .distinctBy { it.subscriptionId }
            .map { SmsSubscriptionCandidate(it.subscriptionId, it.slotIndex, smsCapable = true, enabled = true) }

    /**
     * Pick the SIM for a text. [requested] wins. Otherwise [selected] is the
     * app-selected SIM when it could be mapped to an active subscription.
     * [selectedIsUnresolvedSim] is true when the selected line is a SIM but
     * its subscription id could not be named; in that case the result is a
     * visible choice/error, never a silent send on another SIM.
     */
    fun decide(
        active: List<SmsTextSubscription>?,
        requested: Int?,
        selected: Int?,
        selectedIsUnresolvedSim: Boolean,
        roleReadyNow: Boolean,
    ): SmsSubscriptionEligibilityDecision {
        if (!roleReadyNow) {
            return SmsSubscriptionEligibility.decide(candidates(active), requested ?: selected, roleReadyNow = false)
        }
        val candidates = candidates(active)
        val selection = requested ?: selected
        if (requested == null && selectedIsUnresolvedSim) {
            // The user selected a SIM line but we cannot prove which active
            // subscription it is. Using the only active SIM would send on a
            // SIM the user did not choose, so fail closed with a visible
            // choice/error even when exactly one candidate exists (#1299
            // review: honor the unresolved selection literally).
            return when (candidates.size) {
                0 -> SmsSubscriptionEligibilityDecision.NoneEligible
                else -> SmsSubscriptionEligibilityDecision.SelectionStale(selected ?: -1)
            }
        }
        return SmsSubscriptionEligibility.decide(candidates, selection, roleReadyNow = true)
    }
}
