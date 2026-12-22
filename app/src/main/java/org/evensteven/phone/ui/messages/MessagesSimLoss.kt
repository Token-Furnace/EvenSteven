package org.evensteven.phone.ui.messages

import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision

/**
 * Pure SIM-loss gate + block latch for the Messages composer (issue #41 AC2
 * user leg).
 *
 * Android-free and Compose-free: primitives only, mirroring [MessagesState]'s
 * style, so this file is JVM-testable without Android or repo SDK types. The
 * single allowed external type is
 * [org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision]; everything
 * else is `Int`/`String`/`Boolean` or local sealed types. No UI strings are
 * produced anywhere here — [Blocked.lineLabel] only carries the caller's
 * chosen-line label so the wiring layer can render plain words.
 *
 * Contract (AC2): when the chosen SIM disappears mid-compose or mid-send the
 * composer keeps the draft, shows in plain words why the send did not happen
 * (which line was chosen, that it is no longer available), requires a NEW
 * EXPLICIT choice of line before any send, and NEVER falls back automatically
 * to another SIM or SIP. Every not-sent path is user-visible through a
 * [Blocked] verdict or a non-sim-loss failure detail; the cellular send logic
 * itself is untouched.
 */

/**
 * Verdict of one pre-send SIM-loss gate run.
 *
 * [Sendable] only when the uniqueness decision names exactly the chosen
 * subscription; every other outcome is [Blocked] so the draft is retained
 * and a fresh explicit choice is required.
 */
sealed interface SimLossGate

/** The chosen subscription may be sent on. */
data object Sendable : SimLossGate

/**
 * The send must not happen. [reasonKind] says why in plain-words terms;
 * [selectedSubscriptionId] is the subscription id the block concerns (the
 * stale chosen one when the chosen line is gone, null when unknown or
 * not subscription-specific); [lineLabel] names the chosen line so the
 * UI can say which line was chosen and that it is no longer available.
 */
data class Blocked(
    val reasonKind: SimLossReasonKind,
    val selectedSubscriptionId: Int? = null,
    val lineLabel: String? = null,
) : SimLossGate

/** Why a send is blocked, in plain-words terms (never a UI string itself). */
sealed interface SimLossReasonKind {
    /**
     * The explicit selection is stale: gone, disabled, not SMS-capable, or
     * simply not the subscription the uniqueness decision names. A NEW
     * explicit choice is required; nothing is silently re-targeted.
     */
    data object SelectionStale : SimLossReasonKind

    /** No subscription is eligible at all; nothing may be sent. */
    data object NoneEligible : SimLossReasonKind

    /** Several subscriptions are eligible; the user must choose explicitly. */
    data object AmbiguousRequiresChoice : SimLossReasonKind

    /**
     * The SMS role/permission evidence is not ready. [role] is the raw
     * not-ready category name (fixed values: `UNAVAILABLE`, `NOT_HELD`,
     * `MISSING_PERMISSION`, `REVOKED`; `READY` never reaches here because the
     * uniqueness gate only reports NotReady when the evidence is not READY).
     */
    data class NotReady(val role: String) : SimLossReasonKind
}

/**
 * Pre-send gate: turn a fresh uniqueness [decision] into a send verdict for
 * the chosen line.
 *
 * Rules:
 * - [SmsSubscriptionEligibilityDecision.UniqueEligible] is [Sendable]
 *   ONLY when it names exactly the chosen subscription id
 *   ([chosenSubscriptionId]). A UniqueEligible naming a DIFFERENT
 *   subscription still blocks — never silently re-target the draft to it.
 *   With no chosen subscription id at all the verdict is fail-closed blocked
 *   as well: a carrier send requires an explicit choice of line.
 * - [SmsSubscriptionEligibilityDecision.SelectionStale] blocks with kind
 *   [SimLossReasonKind.SelectionStale], carrying the stale selection id.
 * - [SmsSubscriptionEligibilityDecision.NoneEligible] blocks with kind
 *   [SimLossReasonKind.NoneEligible].
 * - [SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice] blocks with
 *   kind [SimLossReasonKind.AmbiguousRequiresChoice].
 * - [SmsSubscriptionEligibilityDecision.NotReady] blocks with kind
 *   [SimLossReasonKind.NotReady(role)] carrying the raw not-ready category.
 *
 * Pure: no strings are built, no side effects; [lineLabel] is carried
 * verbatim onto [Blocked.lineLabel] so the wiring can name the
 * chosen line in plain words.
 */
fun simLossBlock(
    decision: SmsSubscriptionEligibilityDecision,
    chosenSubscriptionId: Int?,
    lineLabel: String?
): SimLossGate = when (decision) {
    is SmsSubscriptionEligibilityDecision.UniqueEligible ->
        if (chosenSubscriptionId != null &&
            decision.candidate.subscriptionId == chosenSubscriptionId
        ) {
            Sendable
        } else {
            Blocked(
                reasonKind = SimLossReasonKind.SelectionStale,
                selectedSubscriptionId = chosenSubscriptionId,
                lineLabel = lineLabel,
            )
        }
    is SmsSubscriptionEligibilityDecision.SelectionStale ->
        Blocked(
            reasonKind = SimLossReasonKind.SelectionStale,
            selectedSubscriptionId = decision.selectedSubscriptionId,
            lineLabel = lineLabel,
        )
    SmsSubscriptionEligibilityDecision.NoneEligible ->
        Blocked(
            reasonKind = SimLossReasonKind.NoneEligible,
            selectedSubscriptionId = chosenSubscriptionId,
            lineLabel = lineLabel,
        )
    is SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice ->
        Blocked(
            reasonKind = SimLossReasonKind.AmbiguousRequiresChoice,
            selectedSubscriptionId = chosenSubscriptionId,
            lineLabel = lineLabel,
        )
    is SmsSubscriptionEligibilityDecision.NotReady ->
        Blocked(
            reasonKind = SimLossReasonKind.NotReady(decision.eligibility.name),
            selectedSubscriptionId = chosenSubscriptionId,
            lineLabel = lineLabel,
        )
}

/**
 * Convenience overload without a tracked chosen subscription id. Fail-closed:
 * without a chosen subscription id a UniqueEligible decision can never match,
 * so it blocks (never silently re-target); a [SelectionStale] decision still
 * reports its own stale id.
 */
fun simLossBlock(
    decision: SmsSubscriptionEligibilityDecision,
    lineLabel: String?
): SimLossGate = simLossBlock(decision, chosenSubscriptionId = null, lineLabel = lineLabel)

/**
 * Late/mid-send category mapping: translate a fixed category string the
 * carrier send returns on subscription loss into a [Blocked]
 * sim-loss block naming the chosen line, or null when the category is not a
 * definitive sim-loss block.
 *
 * Categories, each documented:
 * - `"carrier_gate_refused"` — the carrier send gate refused before/while
 *   dispatching on the chosen line: sim-loss block naming the chosen line
 *   (kind [SimLossReasonKind.SelectionStale], the chosen line is no longer
 *   available). The draft is retained for a fresh explicit choice.
 * - `"carrier_send_subscription_lost"` — the bound subscription was lost
 *   mid-dispatch: definitive sim-loss block naming the chosen line (kind
 *   [SimLossReasonKind.SelectionStale]). Retained parts stay under the
 *   original subscription id; a fresh explicit choice is required.
 * - `"carrier_send_partial_failure"` — settled with at least one part
 *   FAILED while others were accepted: stays a failure detail, NOT a
 *   sim-loss block (null here); the failure-detail path surfaces it without
 *   ever offering a verbatim resend of the whole message.
 * - `"sms_role_not_held"` — the SMS role gate was closed at send time: not
 *   sim-loss-specific (null here; infrastructure/role refusal, surfaced as
 *   the ordinary failure detail, never as a chosen-line block).
 * - `"no_sms_manager"` — no SMS manager resolved for the subscription: not
 *   sim-loss-specific (null here; infrastructure failure detail).
 * - `"divide_failed"` — message division failed: not sim-loss-specific
 *   (null here; infrastructure failure detail).
 * - `"carrier_send_has_unknown"` — acceptance is genuinely uncertain (an
 *   UNKNOWN part may already have been accepted): uncertain, NOT a
 *   definitive block (null here; the neutral not-confirmed presentation
 *   stands, no resend offer).
 * - any unknown category — null: never invent a sim-loss block for a
 *   category this layer does not know.
 *
 * Pure and total: every input maps to a [Blocked] naming the line
 * or null; no strings are built, [lineLabel] is carried verbatim.
 */
fun mapCategory(category: String, lineLabel: String?): Blocked? = when (category) {
    "carrier_gate_refused",
    "carrier_send_subscription_lost" ->
        Blocked(
            reasonKind = SimLossReasonKind.SelectionStale,
            selectedSubscriptionId = null,
            lineLabel = lineLabel,
        )
    else -> null
}

// ---------------------------------------------------------------------------
// SimLossLatch: pure block latch for the composer
// ---------------------------------------------------------------------------

/**
 * Events for [SimLossLatch].
 */
sealed interface SimLossLatchEvent {
    /** A sim-loss block was reported ([reason] is the [Blocked]). */
    data class OnBlocked(val reason: Blocked) : SimLossLatchEvent

    /**
     * The user made a NEW EXPLICIT choice of line ([lineId]). Clears
     * blocked+reason and records the chosen line; NEVER sends — see
     * [SimLossLatch.sendableAfterChoice], which must stay false until an
     * explicit send action.
     */
    data class OnLineChosen(val lineId: String) : SimLossLatchEvent

    /**
     * A send was dispatched. Clears the block only on success
     * ([success] == true); a failed dispatch keeps the block. On success the
     * choice has been acted on by the explicit send action.
     */
    data class OnSendDispatched(val success: Boolean = true) : SimLossLatchEvent

    /** The draft changed. Keeps the block (and every other field). */
    data object OnDraftChanged : SimLossLatchEvent
}

/**
 * Pure block latch for the composer (issue #41 AC2 user leg).
 *
 * [blocked] latches the sim-loss block, [reason] the [Blocked]
 * behind it, [chosenLineId] the line the user chose last, and
 * [sendableAfterChoice] whether an explicit send action has happened after
 * the choice — a choice alone NEVER auto-sends (changing selection alone must
 * never auto-send); only an explicit send action ([OnSendDispatched] success)
 * flips it.
 */
data class SimLossLatch(
    val blocked: Boolean = false,
    val reason: Blocked? = null,
    val chosenLineId: String? = null,
    val sendableAfterChoice: Boolean = false,
) {
    /** Nothing may be sent while blocked, and only after an explicit send action after the choice. */
    val sendable: Boolean get() = !blocked && sendableAfterChoice
}

/**
 * Pure total reducer for [SimLossLatch].
 *
 * - [SimLossLatchEvent.OnBlocked] sets the block and its reason; the choice
 *   recorded so far is kept (it is stale now, but it is still the line the
 *   user chose) and auto-send is cleared.
 * - [SimLossLatchEvent.OnLineChosen] clears blocked+reason and records the new
 *   chosen line; it NEVER sends — [SimLossLatch.sendableAfterChoice] stays
 *   false until an explicit send action ([SimLossLatchEvent.OnSendDispatched]
 *   success), so changing selection alone never auto-sends.
 * - [SimLossLatchEvent.OnSendDispatched] clears the block only on success
 *   (failed dispatch keeps blocked+reason and auto-send cleared); on success
 *   the explicit send action has happened.
 * - [SimLossLatchEvent.OnDraftChanged] keeps the block (draft edits never
 *   lift or re-assert a loss block by themselves).
 */
fun reduceSimLossLatch(state: SimLossLatch, event: SimLossLatchEvent): SimLossLatch = when (event) {
    is SimLossLatchEvent.OnBlocked -> state.copy(
        blocked = true,
        reason = event.reason,
        sendableAfterChoice = false,
    )
    is SimLossLatchEvent.OnLineChosen -> state.copy(
        blocked = false,
        reason = null,
        chosenLineId = event.lineId,
        sendableAfterChoice = false,
    )
    is SimLossLatchEvent.OnSendDispatched -> if (event.success) {
        state.copy(blocked = false, reason = null, sendableAfterChoice = true)
    } else {
        state.copy(sendableAfterChoice = false)
    }
    SimLossLatchEvent.OnDraftChanged -> state.copy()
}
