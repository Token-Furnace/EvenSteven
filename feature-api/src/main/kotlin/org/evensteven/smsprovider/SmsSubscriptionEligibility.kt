package org.evensteven.smsprovider

/**
 * Pure unique-eligibility gate for carrier SMS subscriptions (issue #41).
 *
 * No Android imports: a platform adapter supplies one candidate row per
 * subscription plus a fresh [SmsEligibility] reading, and this object
 * decides whether exactly one subscription may be used. It mirrors the
 * plain-data style of the phone-account eligibility predicate, but is
 * SMS-specific: a VOICE-capable PhoneAccount is not evidence a
 * subscription can send SMS, so capability is modeled explicitly here
 * ([SmsSubscriptionCandidate.smsCapable]) instead of being inferred from
 * voice eligibility.
 *
 * Rules, in order:
 *
 * 1. Not-ready dominates: [SmsEligibility] other than READY always yields
 *    [SmsSubscriptionEligibilityDecision.NotReady], whatever the
 *    candidates or selection say.
 * 2. A candidate is eligible only when smsCapable and enabled. Disabled
 *    and SMS-incapable candidates are excluded before counting.
 * 3. With an explicit user selection, it must match exactly one eligible
 *    candidate. No exact match (gone, disabled, or SMS-incapable) yields
 *    [SmsSubscriptionEligibilityDecision.SelectionStale]: the draft is
 *    retained and the user must choose again — the selection is never
 *    silently moved to another subscription.
 * 4. With no selection and exactly one eligible candidate, that candidate
 *    is [SmsSubscriptionEligibilityDecision.UniqueEligible].
 * 5. With no selection and more than one eligible candidate, the result
 *    is [SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice] —
 *    even when exactly one candidate is the default SMS subscription.
 *    Picking the default silently could send on a subscription the user
 *    did not choose for this message; requiring an explicit choice is
 *    deliberately stricter than following the platform default.
 * 6. With no selection and no eligible candidates:
 *    [SmsSubscriptionEligibilityDecision.NoneEligible].
 *
 * Duplicate candidate rows for one subscription id are not deduplicated:
 * rule 3 then cannot match "exactly one", and rule 5 counts rows. The
 * adapter must supply at most one row per subscription id.
 */

/** One subscription as observed by the SMS eligibility adapter. */
data class SmsSubscriptionCandidate(
    val subscriptionId: Int,
    val slotIndex: Int,
    val smsCapable: Boolean,
    val enabled: Boolean,
    val isDefaultSmsSubscription: Boolean = false,
) {
    init {
        require(subscriptionId >= 0) { "subscription id must not be negative" }
    }

    /** Eligible for SMS sending before uniqueness/selection is considered. */
    val eligible: Boolean
        get() = smsCapable && enabled
}

/** Outcome of [SmsSubscriptionEligibility.decide]. */
sealed interface SmsSubscriptionEligibilityDecision {
    /** Exactly one subscription may be used: [candidate]. */
    data class UniqueEligible(
        val candidate: SmsSubscriptionCandidate,
    ) : SmsSubscriptionEligibilityDecision

    /** No selection was made and no candidate is eligible. */
    data object NoneEligible : SmsSubscriptionEligibilityDecision

    /** Several candidates are eligible; the user must choose explicitly. */
    data class AmbiguousRequiresChoice(
        val candidates: List<SmsSubscriptionCandidate>,
    ) : SmsSubscriptionEligibilityDecision

    /**
     * The explicit selection no longer matches exactly one eligible
     * candidate. Retain the draft and require a new choice; never retry
     * through another subscription.
     */
    data class SelectionStale(
        val selectedSubscriptionId: Int,
    ) : SmsSubscriptionEligibilityDecision

    /** Fresh role/permission evidence is not READY; nothing may be sent. */
    data class NotReady(
        val eligibility: SmsEligibility,
    ) : SmsSubscriptionEligibilityDecision
}

/** Pure decision object for unique SMS subscription eligibility. */
object SmsSubscriptionEligibility {

    /**
     * Decide from [candidates], the caller's explicit selection
     * ([selectedSubscriptionId], null when the user has not chosen), and
     * a fresh [eligibility] reading taken immediately before the send.
     */
    fun decide(
        candidates: List<SmsSubscriptionCandidate>,
        selectedSubscriptionId: Int?,
        eligibility: SmsEligibility,
    ): SmsSubscriptionEligibilityDecision {
        if (eligibility != SmsEligibility.READY) {
            return SmsSubscriptionEligibilityDecision.NotReady(eligibility)
        }
        val eligible = candidates.filter { it.eligible }
        if (selectedSubscriptionId != null) {
            val matches = eligible.filter {
                it.subscriptionId == selectedSubscriptionId
            }
            return if (matches.size == 1) {
                SmsSubscriptionEligibilityDecision.UniqueEligible(matches.single())
            } else {
                SmsSubscriptionEligibilityDecision.SelectionStale(
                    selectedSubscriptionId)
            }
        }
        return when (eligible.size) {
            0 -> SmsSubscriptionEligibilityDecision.NoneEligible
            1 -> SmsSubscriptionEligibilityDecision.UniqueEligible(eligible.single())
            else -> SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice(eligible)
        }
    }

    /**
     * Boolean form of [decide]: [roleReadyNow] is the caller's fresh
     * "the SMS role and its permissions are ready right now" signal,
     * typically `eligibilityOf(snapshot) == SmsEligibility.READY` computed
     * by the adapter at send time. A false signal is reported as
     * [SmsEligibility.UNAVAILABLE]; use the enum form when the caller
     * needs the precise not-ready category preserved.
     */
    fun decide(
        candidates: List<SmsSubscriptionCandidate>,
        selectedSubscriptionId: Int?,
        roleReadyNow: Boolean,
    ): SmsSubscriptionEligibilityDecision = decide(
        candidates = candidates,
        selectedSubscriptionId = selectedSubscriptionId,
        eligibility = if (roleReadyNow) {
            SmsEligibility.READY
        } else {
            SmsEligibility.UNAVAILABLE
        },
    )
}
