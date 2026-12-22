package org.evensteven.phone.messaging

import org.evensteven.smsprovider.OutgoingDispatchOutcome
import org.evensteven.smsprovider.OutgoingSmsDispatcher
import org.evensteven.smsprovider.OutgoingSmsFailure
import org.evensteven.smsprovider.OutgoingSmsMessageRollup
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.evensteven.smsprovider.OutgoingSmsPartState
import org.evensteven.smsprovider.OutgoingSmsState
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision

/**
 * Pre-dispatch gate for the carrier SMS bridge. Reasons are fixed
 * category strings and never contain account, recipient or message data.
 */
sealed interface CarrierSmsSendGate {
    /** The resolved FSM subscription id may be queued/dispatched on. */
    data class Dispatch(val subscriptionId: Int) : CarrierSmsSendGate

    /**
     * The subscription mapping resolved to null, or to a different id than
     * the id the parts are already bound to. Nothing is queued or
     * dispatched; retained parts stay under their original id and the
     * caller must obtain a fresh explicit selection.
     */
    data object SubscriptionLost : CarrierSmsSendGate

    /** The gate itself failed closed (category-only [reason]). */
    data class Failed(val reason: String) : CarrierSmsSendGate

    /**
     * The uniqueness gate did not produce a UniqueEligible decision for
     * this reference (ambiguous, none eligible, stale selection, or not
     * ready). Nothing is queued or dispatched.
     */
    data class NotEligible(
        val decision: SmsSubscriptionEligibilityDecision,
    ) : CarrierSmsSendGate
}

/**
 * Result of one late carrier report applied through the gateway
 * (issue #41 gate). Outcomes carry no recipient or body text beyond the
 * part record itself ([OutgoingSmsPart.toString] excludes the body);
 * [UnknownPart] carries nothing at all — callers that log it must log
 * only [CarrierSmsSendGateway.REASON_UNKNOWN_PART_REPORT].
 */
sealed interface CarrierSmsReportOutcome {
    /** On-time transition applied (SENT -> DELIVERED, SENT -> FAILED delivery failure). */
    data class Applied(val part: OutgoingSmsPart) : CarrierSmsReportOutcome

    /** An UNKNOWN part reconciled late (UNKNOWN -> SENT/DELIVERED/FAILED). */
    data class AppliedLate(val part: OutgoingSmsPart) : CarrierSmsReportOutcome

    /** The part was already at or past the reported state; no-op. */
    data class Duplicate(val part: OutgoingSmsPart) : CarrierSmsReportOutcome

    /** Pre-dispatch/terminal part (QUEUED/SENDING/FAILED/lost); unchanged. */
    data class IgnoredTerminal(val part: OutgoingSmsPart) : CarrierSmsReportOutcome

    /** No part with that id exists; nothing changed. */
    data object UnknownPart : CarrierSmsReportOutcome
}

/** Result of one [CarrierSmsSendGateway.sendMessage] attempt. */
sealed interface CarrierSmsSendOutcome {
    /** Gate refused; the FSM was not asked to dispatch anything. */
    data class Blocked(val gate: CarrierSmsSendGate) : CarrierSmsSendOutcome

    /**
     * Gate passed and the FSM dispatch ran for [subscriptionId].
     * [outcomes] is empty when no part was QUEUED (already settled);
     * [rollup] always reflects the current whole-message state.
     */
    data class Attempted(
        val subscriptionId: Int,
        val outcomes: List<OutgoingDispatchOutcome>,
        val rollup: OutgoingSmsMessageRollup,
    ) : CarrierSmsSendOutcome
}

/**
 * Main-safe, Android-free bridge between an explicit [SubscriptionRef]
 * and the pure carrier SMS dispatch FSM (issue #41 residual slice).
 *
 * [VoipMessageGatewayBinding.decide] is deliberately unchanged: it stays
 * the ready-only SIP/gateway binding seam. This gateway sits beside it
 * as the carrier integration point. An injected [resolveSubscriptionId]
 * maps a reference to the FSM subscription id; an optional
 * [selectionGate] lets the caller consult the pure uniqueness decision
 * ([SmsSubscriptionEligibilityDecision]) before anything is queued.
 * When no selection gate is supplied the resolver mapping alone gates,
 * exactly like the binding seam.
 *
 * Draft retention: when the gate refuses a send, this class does not
 * call the FSM dispatcher at all, so queued parts remain QUEUED under
 * their original subscription id for the caller to retain as a draft
 * and re-present after a fresh explicit selection. It never dispatches
 * through another subscription and never falls back to another
 * transport. Marking parts SUBSCRIPTION_LOST in the FSM is a separate
 * explicit act ([markSubscriptionLost]).
 *
 * No Android imports and no platform carrier adapter types live here;
 * the live sender binding stays behind the injected FSM resolver owned
 * by the caller.
 */
class CarrierSmsSendGateway(
    private val dispatcher: OutgoingSmsDispatcher,
    private val resolveSubscriptionId: (SubscriptionRef) -> Int?,
    private val selectionGate: ((SubscriptionRef) -> SmsSubscriptionEligibilityDecision)? = null,
) {
    companion object {
        const val REASON_RESOLVER_ERROR = "subscription_resolver_error"
        const val REASON_SELECTION_GATE_ERROR = "selection_gate_error"
        const val REASON_EMPTY_MESSAGE = "empty_message"
        const val REASON_UNKNOWN_MESSAGE = "unknown_message"
        const val REASON_MIXED_SUBSCRIPTION = "mixed_subscription_message"

        /** Category-only log token for a report naming an unknown part. */
        const val REASON_UNKNOWN_PART_REPORT = "unknown_part_report"
    }

    /**
     * Resolve [ref] to an FSM subscription id without dispatching. When
     * [expectedSubscriptionId] is given (parts already bound to it), a
     * mapping to any other id — or to null — is [SubscriptionLost].
     */
    fun gate(
        ref: SubscriptionRef,
        expectedSubscriptionId: Int? = null,
    ): CarrierSmsSendGate {
        selectionGate?.let { decide ->
            val decision = try {
                decide(ref)
            } catch (_: Exception) {
                return CarrierSmsSendGate.Failed(REASON_SELECTION_GATE_ERROR)
            }
            val usable = decision is SmsSubscriptionEligibilityDecision.UniqueEligible &&
                decision.candidate.subscriptionId == ref.subscriptionId
            if (!usable) return CarrierSmsSendGate.NotEligible(decision)
        }
        val mapped = try {
            resolveSubscriptionId(ref)
        } catch (_: Exception) {
            return CarrierSmsSendGate.Failed(REASON_RESOLVER_ERROR)
        }
        if (mapped == null) return CarrierSmsSendGate.SubscriptionLost
        if (expectedSubscriptionId != null && mapped != expectedSubscriptionId) {
            return CarrierSmsSendGate.SubscriptionLost
        }
        return CarrierSmsSendGate.Dispatch(mapped)
    }

    /**
     * Queue a multipart draft under the mapped subscription id. A
     * refused gate queues nothing; the caller retains the draft text.
     */
    fun queueMessage(
        ref: SubscriptionRef,
        messageId: String,
        bodies: List<String>,
    ): CarrierSmsSendGate {
        if (bodies.isEmpty()) {
            return CarrierSmsSendGate.Failed(REASON_EMPTY_MESSAGE)
        }
        return when (val gate = gate(ref)) {
            is CarrierSmsSendGate.Dispatch -> {
                dispatcher.queueMessage(messageId, gate.subscriptionId, bodies)
                gate
            }
            else -> gate
        }
    }

    /**
     * Send a previously queued message only when [ref] still maps to the
     * subscription its parts are bound to. Any other outcome dispatches
     * nothing and leaves the parts retained under the original id.
     */
    fun sendMessage(
        ref: SubscriptionRef,
        messageId: String,
    ): CarrierSmsSendOutcome {
        val parts = dispatcher.partsOfMessage(messageId)
        if (parts.isEmpty()) {
            return CarrierSmsSendOutcome.Blocked(
                CarrierSmsSendGate.Failed(REASON_UNKNOWN_MESSAGE))
        }
        val boundSubscriptionId = parts.first().subscriptionId
        if (parts.any { it.subscriptionId != boundSubscriptionId }) {
            return CarrierSmsSendOutcome.Blocked(
                CarrierSmsSendGate.Failed(REASON_MIXED_SUBSCRIPTION))
        }
        return when (val gate = gate(ref, boundSubscriptionId)) {
            is CarrierSmsSendGate.Dispatch -> {
                val steps = dispatcher.dispatchMessage(messageId)
                CarrierSmsSendOutcome.Attempted(
                    subscriptionId = gate.subscriptionId,
                    outcomes = steps.map { it.outcome },
                    rollup = dispatcher.messageRollup(messageId),
                )
            }
            else -> CarrierSmsSendOutcome.Blocked(gate)
        }
    }

    /** Parts retained for [messageId], in part order, under their bound id. */
    fun retainedParts(messageId: String): List<OutgoingSmsPart> =
        dispatcher.partsOfMessage(messageId)

    /** Explicit FSM-level loss marking; never re-targets any part. */
    fun markSubscriptionLost(subscriptionId: Int) {
        dispatcher.onSubscriptionLost(subscriptionId)
    }

    /**
     * Apply a late carrier SENT (acceptance) report for [partId]
     * (issue #41 late-report gate). An UNKNOWN part — finalized after a
     * sender timeout/uncertain outcome — reconciles to SENT; SENT and
     * DELIVERED parts treat it as a duplicate; terminal pre-dispatch
     * states ignore it. See [CarrierSmsReportOutcome].
     */
    fun onSentReport(partId: OutgoingSmsPartId): CarrierSmsReportOutcome {
        val before = dispatcher.part(partId) ?: return CarrierSmsReportOutcome.UnknownPart
        val after = checkNotNull(dispatcher.onSentReport(partId))
        return when (before.state) {
            OutgoingSmsPartState.UNKNOWN -> CarrierSmsReportOutcome.AppliedLate(after)
            OutgoingSmsPartState.SENT, OutgoingSmsPartState.DELIVERED ->
                CarrierSmsReportOutcome.Duplicate(after)
            else -> CarrierSmsReportOutcome.IgnoredTerminal(after)
        }
    }

    /**
     * Apply a carrier DELIVERED report for [partId]. SENT -> DELIVERED on
     * time; UNKNOWN -> DELIVERED late (delivery confirms acceptance);
     * DELIVERED treats it as a duplicate; terminal pre-dispatch states
     * ignore it. See [CarrierSmsReportOutcome].
     */
    fun onDeliveryReport(partId: OutgoingSmsPartId): CarrierSmsReportOutcome {
        val before = dispatcher.part(partId) ?: return CarrierSmsReportOutcome.UnknownPart
        val after = checkNotNull(dispatcher.onDeliveryReport(partId))
        return when (before.state) {
            OutgoingSmsPartState.SENT -> CarrierSmsReportOutcome.Applied(after)
            OutgoingSmsPartState.UNKNOWN -> CarrierSmsReportOutcome.AppliedLate(after)
            OutgoingSmsPartState.DELIVERED -> CarrierSmsReportOutcome.Duplicate(after)
            else -> CarrierSmsReportOutcome.IgnoredTerminal(after)
        }
    }

    /**
     * Apply a carrier SENT report that definitively refused the part (a
     * non-RESULT_OK sent broadcast). An UNKNOWN part — finalized after a
     * sender timeout/uncertain outcome — settles FAILED with the refusal
     * category instead of vanishing; SENT/DELIVERED parts treat it as a
     * duplicate; terminal pre-dispatch states ignore it. See
     * [CarrierSmsReportOutcome].
     */
    fun onSentRefusedReport(
        partId: OutgoingSmsPartId,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.SEND_FAILED,
    ): CarrierSmsReportOutcome {
        val before = dispatcher.part(partId) ?: return CarrierSmsReportOutcome.UnknownPart
        val after = checkNotNull(dispatcher.onSentRefusedReport(partId, failure))
        return when (before.state) {
            OutgoingSmsPartState.UNKNOWN -> CarrierSmsReportOutcome.AppliedLate(after)
            OutgoingSmsPartState.SENT, OutgoingSmsPartState.DELIVERED,
            OutgoingSmsPartState.FAILED ->
                CarrierSmsReportOutcome.Duplicate(after)
            else -> CarrierSmsReportOutcome.IgnoredTerminal(after)
        }
    }

    /**
     * Apply a carrier delivery-failure report (a non-RESULT_OK DELIVERED
     * broadcast). A SENT part transitions FAILED with the delivery-failure
     * category so message state stops reading SENT-awaiting-delivery-forever;
     * an UNKNOWN part settles FAILED late instead of vanishing; DELIVERED
     * and FAILED parts treat it as a duplicate; terminal pre-dispatch states
     * ignore it. See [CarrierSmsReportOutcome].
     */
    fun onDeliveryFailedReport(
        partId: OutgoingSmsPartId,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.DELIVERY_FAILED,
    ): CarrierSmsReportOutcome {
        val before = dispatcher.part(partId) ?: return CarrierSmsReportOutcome.UnknownPart
        val after = checkNotNull(dispatcher.onDeliveryFailedReport(partId, failure))
        return when (before.state) {
            OutgoingSmsPartState.SENT -> CarrierSmsReportOutcome.Applied(after)
            OutgoingSmsPartState.UNKNOWN -> CarrierSmsReportOutcome.AppliedLate(after)
            OutgoingSmsPartState.DELIVERED, OutgoingSmsPartState.FAILED ->
                CarrierSmsReportOutcome.Duplicate(after)
            else -> CarrierSmsReportOutcome.IgnoredTerminal(after)
        }
    }

    fun snapshot(): OutgoingSmsState = dispatcher.snapshot()
}
