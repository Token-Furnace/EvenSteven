package org.evensteven.smsprovider

/**
 * Pure outgoing carrier SMS send state machine (issue #41).
 *
 * No Android imports: the eligibility provider, the subscription resolver and
 * the sender are injected interfaces, so the core is JVM-testable. Every part
 * is bound to an explicit subscription id when queued and is only ever
 * dispatched through that id. A subscription that changed or disappeared
 * never re-targets a part: the remaining parts are retained as
 * [OutgoingSmsPartState.SUBSCRIPTION_LOST] under the original id.
 *
 * This module has no log channel, so nothing here logs. Failures are recorded
 * as an [OutgoingSmsFailure] category only: no recipient, body, subscription
 * number or exception message is stored or formatted.
 */

/** Identity of one outgoing part; stable across every state change. */
data class OutgoingSmsPartId(
    val messageId: String,
    val partIndex: Int,
) {
    init {
        require(messageId.isNotBlank()) { "message id must not be blank" }
        require(partIndex >= 0) { "part index must not be negative" }
    }
}

/**
 * Per-part state machine:
 *
 * ```
 * QUEUED -> SENDING -> SENT -> DELIVERED
 *                  \-> FAILED
 *                  \-> UNKNOWN
 *                  \-> SUBSCRIPTION_LOST
 * ```
 *
 * [SENDING] is in flight only. [SENT] means the carrier accepted the part;
 * [DELIVERED] is the later, separate carrier delivery report. [FAILED] is
 * terminal for the automatic machine: nothing is retried implicitly, because
 * a retry could duplicate a send whose outcome is unknown.
 * [SUBSCRIPTION_LOST] is terminal-ish: the part stays in the registry under
 * its original subscription id for inspection and an explicit future retry;
 * it is never re-targeted to another subscription.
 *
 * [UNKNOWN] means acceptance is ambiguous: the sender threw, returned
 * [SmsSendResult.Uncertain], or the part was restored from an in-flight
 * [SENDING] after process death. The carrier may or may not have accepted
 * it, so it is terminal for the automatic machine exactly like a settled
 * part: never automatically resent and excluded from redispatch. A missing
 * delivery report is NOT unknown: an accepted part stays [SENT] until (or
 * unless) a delivery report arrives.
 *
 * One exception reconciles an [UNKNOWN] part after the fact (issue #41
 * late-report gate): a later carrier SENT or DELIVERED report for that
 * exact part id is the carrier's own confirmation, so the part becomes
 * SENT/DELIVERED with [OutgoingSmsPart.lateReconciled] set. Reconciliation
 * changes bookkeeping only — the part was still dispatched exactly once
 * and is never resent. Failure reports settle a part the same late way
 * without vanishing: a definitively refused SENT report settles an UNKNOWN
 * part FAILED ([OutgoingSmsFailure.SEND_FAILED]), and a carrier
 * delivery-failure report moves SENT/UNKNOWN to FAILED with
 * [OutgoingSmsFailure.DELIVERY_FAILED] so message state stops reading
 * SENT-awaiting-delivery-forever.
 */
enum class OutgoingSmsPartState {
    QUEUED,
    SENDING,
    SENT,
    DELIVERED,
    FAILED,
    UNKNOWN,
    SUBSCRIPTION_LOST;

    /**
     * Whether the carrier accepted this part. [DELIVERED] is a post-send
     * state, so it still counts as sent; delivery is tracked separately.
     */
    val wasSent: Boolean
        get() = this == SENT || this == DELIVERED
}

/**
 * Category-only failure reason. It never carries text, a number or an
 * exception message; user-visible copy is mapped from the category elsewhere.
 */
enum class OutgoingSmsFailure {
    /** Fresh eligibility was not READY immediately before dispatch. */
    INELIGIBLE,

    /** The resolver does not know the bound subscription. */
    SUBSCRIPTION_UNKNOWN,

    /** The resolver answered for a different subscription than the bound one. */
    SUBSCRIPTION_CHANGED,

    /** The sender reported failure without throwing. */
    SEND_FAILED,

    /**
     * The sender threw; only the category is kept, never the message.
     * Legacy persisted category kept for snapshot compatibility: new code
     * records an ambiguous throw as [SENDER_UNCERTAIN] on an UNKNOWN part,
     * because the send may already have been accepted.
     */
    SENDER_ERROR,

    /**
     * Acceptance is ambiguous: the sender threw or returned
     * [SmsSendResult.Uncertain]. The part is UNKNOWN and is never resent
     * automatically.
     */
    SENDER_UNCERTAIN,

    /**
     * The carrier reported the delivery failed (a non-RESULT_OK DELIVERED
     * report). Category only; the part reads FAILED instead of SENT
     * awaiting a delivery report forever.
     */
    DELIVERY_FAILED,
}

/**
 * One outgoing part. [body] is carried for the sender but is deliberately
 * absent from [toString], so a debug print cannot leak message content.
 */
data class OutgoingSmsPart(
    val id: OutgoingSmsPartId,
    val subscriptionId: Int,
    val body: String,
    val state: OutgoingSmsPartState = OutgoingSmsPartState.QUEUED,
    val failure: OutgoingSmsFailure? = null,
    /**
     * True when a carrier SENT/DELIVERED report reconciled this part AFTER
     * it had already been finalized as [OutgoingSmsPartState.UNKNOWN]
     * (issue #41 late-report gate). The late report is the carrier's own
     * confirmation, so it supersedes the ambiguity — and the flag keeps
     * that history visible instead of rewriting it as an on-time accept.
     */
    val lateReconciled: Boolean = false,
) {
    init {
        require(subscriptionId >= 0) { "subscription id must not be negative" }
    }

    override fun toString(): String =
        "OutgoingSmsPart(id=$id, subscriptionId=$subscriptionId, " +
            "state=$state, failure=$failure)"
}

/** Result of one carrier send; no exception text crosses this boundary. */
sealed interface SmsSendResult {
    /** The carrier definitively accepted the part. */
    data object Sent : SmsSendResult

    /** The carrier definitively did not accept the part. */
    data object Failed : SmsSendResult

    /**
     * Acceptance is ambiguous (for example the part was handed over and
     * then the outcome could not be confirmed, or a timeout followed
     * submission). The part becomes UNKNOWN and is never automatically
     * resent. Senders must use this — or throw — instead of [Failed]
     * whenever acceptance cannot be ruled out.
     */
    data object Uncertain : SmsSendResult
}

/**
 * One carrier send permanently bound to [subscriptionId]. Implemented by the
 * Android adapter (for example SmsManager on that subscription) and faked in
 * JVM tests.
 */
interface OutgoingSmsSender {
    /** The explicit subscription this sender may send on. */
    val subscriptionId: Int

    /** Send one part; must not switch to another subscription. */
    fun send(part: OutgoingSmsPart): SmsSendResult
}

/** Resolves an explicit subscription id to its sender; null when unknown or gone. */
fun interface SmsSubscriptionResolver {
    fun resolve(subscriptionId: Int): OutgoingSmsSender?
}

/** Fresh eligibility reading, injected immediately before every dispatch. */
fun interface SmsEligibilityProvider {
    fun current(): SmsEligibility
}

/**
 * Whole-message rollup over per-part states, computed by
 * [OutgoingSmsState.messageRollup]. Precedence is safety-first and total:
 *
 * 1. [HAS_UNKNOWN] — any part is UNKNOWN, whatever else is true. An unknown
 *    part may already have been accepted, so it needs human reconciliation
 *    and must never be resent; it dominates every other reading.
 * 2. [SUBSCRIPTION_LOST] — any part is SUBSCRIPTION_LOST.
 * 3. [IN_PROGRESS] — any part is QUEUED or SENDING (or the message has no
 *    parts at all: an unknown message is not complete).
 * 4. [COMPLETE] — every part was accepted (SENT, or DELIVERED afterwards).
 *    COMPLETE means carrier-accepted, matching
 *    [OutgoingSmsState.messageComplete]; it does not promise delivery.
 *    [OutgoingSmsState.messageAwaitingDelivery] distinguishes the
 *    accepted-but-no-delivery-report-yet case.
 * 5. [PARTIAL_FAILURE] — settled (no QUEUED/SENDING/UNKNOWN/lost part),
 *    not complete, so at least one part FAILED. This includes the
 *    degenerate all-parts-failed message; there is no separate
 *    all-failed value.
 */
enum class OutgoingSmsMessageRollup {
    COMPLETE,
    PARTIAL_FAILURE,
    HAS_UNKNOWN,
    IN_PROGRESS,
    SUBSCRIPTION_LOST,
}

/**
 * Registry of outgoing parts keyed by the explicit subscription id each part
 * is bound to. Parts are never dropped: failed and lost parts stay here for
 * inspection and an explicit retry.
 */
data class OutgoingSmsState(
    val partsBySubscription: Map<Int, Map<OutgoingSmsPartId, OutgoingSmsPart>> =
        emptyMap(),
) {
    fun part(id: OutgoingSmsPartId): OutgoingSmsPart? =
        partsBySubscription.values.asSequence()
            .flatMap { it.values.asSequence() }
            .firstOrNull { it.id == id }

    fun partsFor(subscriptionId: Int): List<OutgoingSmsPart> =
        partsBySubscription[subscriptionId]?.values?.toList().orEmpty()

    fun partsOfMessage(messageId: String): List<OutgoingSmsPart> =
        partsBySubscription.values.asSequence()
            .flatMap { it.values.asSequence() }
            .filter { it.id.messageId == messageId }
            .sortedBy { it.id.partIndex }
            .toList()

    /**
     * A message is complete only when every part was accepted by the carrier
     * (SENT, or DELIVERED afterwards). Delivery reports are tracked per part
     * and never make an unsent part complete.
     */
    fun messageComplete(messageId: String): Boolean {
        val parts = partsOfMessage(messageId)
        return parts.isNotEmpty() && parts.all { it.state.wasSent }
    }

    /** See [OutgoingSmsMessageRollup] for the exact precedence. */
    fun messageRollup(messageId: String): OutgoingSmsMessageRollup {
        val parts = partsOfMessage(messageId)
        if (parts.isEmpty()) return OutgoingSmsMessageRollup.IN_PROGRESS
        if (parts.any { it.state == OutgoingSmsPartState.UNKNOWN }) {
            return OutgoingSmsMessageRollup.HAS_UNKNOWN
        }
        if (parts.any { it.state == OutgoingSmsPartState.SUBSCRIPTION_LOST }) {
            return OutgoingSmsMessageRollup.SUBSCRIPTION_LOST
        }
        if (parts.any {
                it.state == OutgoingSmsPartState.QUEUED ||
                    it.state == OutgoingSmsPartState.SENDING
            }
        ) {
            return OutgoingSmsMessageRollup.IN_PROGRESS
        }
        return if (parts.all { it.state.wasSent }) {
            OutgoingSmsMessageRollup.COMPLETE
        } else {
            OutgoingSmsMessageRollup.PARTIAL_FAILURE
        }
    }

    /**
     * True when every part was accepted but at least one is still SENT
     * rather than DELIVERED: sent, awaiting a delivery report. A missing
     * delivery report is not UNKNOWN — the part stays SENT.
     */
    fun messageAwaitingDelivery(messageId: String): Boolean {
        val parts = partsOfMessage(messageId)
        return parts.isNotEmpty() && parts.all { it.state.wasSent } &&
            parts.any { it.state == OutgoingSmsPartState.SENT }
    }
}

/** What one [OutgoingSmsDispatch.dispatch] attempt did. */
enum class OutgoingDispatchOutcome {
    /** The sender accepted the part: state SENT. */
    SENT,

    /** The part ended FAILED (ineligible or a definitive sender failure). */
    FAILED,

    /** The part ended UNKNOWN; acceptance is ambiguous and it is never resent. */
    UNKNOWN,

    /** The part ended SUBSCRIPTION_LOST; remaining parts are retained. */
    SUBSCRIPTION_LOST,

    /** The part id was never queued; nothing was dispatched. */
    UNKNOWN_PART,

    /** The part was not QUEUED (duplicate dispatch); nothing was dispatched. */
    ALREADY_DISPATCHED,
}

data class OutgoingDispatchStep(
    val state: OutgoingSmsState,
    val part: OutgoingSmsPart?,
    val outcome: OutgoingDispatchOutcome,
)

object OutgoingSmsDispatch {

    fun initial(): OutgoingSmsState = OutgoingSmsState()

    /** Queue one part. An already-known part id is kept unchanged. */
    fun queue(state: OutgoingSmsState, part: OutgoingSmsPart): OutgoingSmsState {
        require(part.state == OutgoingSmsPartState.QUEUED) {
            "only a queued part can be queued"
        }
        if (state.part(part.id) != null) return state
        val bound = state.partsBySubscription[part.subscriptionId].orEmpty()
        return state.copy(partsBySubscription = state.partsBySubscription +
            (part.subscriptionId to (bound + (part.id to part))))
    }

    /**
     * Dispatch one part exactly once. Fresh eligibility is read immediately
     * before the sender; an ineligible part becomes FAILED and the sender is
     * never called. The bound subscription is resolved again: unknown or
     * changed means SUBSCRIPTION_LOST and every still-dispatchable part of
     * that subscription is retained as lost under its original id.
     */
    fun dispatch(
        state: OutgoingSmsState,
        partId: OutgoingSmsPartId,
        eligibility: SmsEligibilityProvider,
        resolver: SmsSubscriptionResolver,
    ): OutgoingDispatchStep {
        val part = state.part(partId) ?: return OutgoingDispatchStep(
            state, null, OutgoingDispatchOutcome.UNKNOWN_PART)
        // Duplicate dispatch guard: one part id is dispatched at most once,
        // including while its first send is still in flight.
        if (part.state != OutgoingSmsPartState.QUEUED) {
            return OutgoingDispatchStep(
                state, part, OutgoingDispatchOutcome.ALREADY_DISPATCHED)
        }
        if (eligibility.current() != SmsEligibility.READY) {
            return fail(state, part, OutgoingSmsFailure.INELIGIBLE)
        }
        val sender = resolver.resolve(part.subscriptionId)
            ?: return subscriptionLost(
                state, part, OutgoingSmsFailure.SUBSCRIPTION_UNKNOWN)
        // A resolver that answers for another subscription must never be
        // used: that would silently resend on the new subscription.
        if (sender.subscriptionId != part.subscriptionId) {
            return subscriptionLost(
                state, part, OutgoingSmsFailure.SUBSCRIPTION_CHANGED)
        }
        val sending = replace(state,
            part.copy(state = OutgoingSmsPartState.SENDING))
        val inFlight = sending.part(partId) ?: part
        val result = try {
            sender.send(inFlight)
        } catch (_: RuntimeException) {
            // Category only: the exception message is never kept. A throw
            // is ambiguous — the carrier may already have accepted the
            // part — so it is UNKNOWN, never a definitive FAILED.
            return unknown(sending, inFlight)
        }
        return when (result) {
            SmsSendResult.Sent -> {
                val sent = replace(sending,
                    inFlight.copy(state = OutgoingSmsPartState.SENT))
                OutgoingDispatchStep(sent, sent.part(partId),
                    OutgoingDispatchOutcome.SENT)
            }
            SmsSendResult.Failed ->
                fail(sending, inFlight, OutgoingSmsFailure.SEND_FAILED)
            SmsSendResult.Uncertain -> unknown(sending, inFlight)
        }
    }

    /**
     * Apply a carrier delivery report (issue #41 late-report gate).
     *
     * - SENT -> DELIVERED (the normal on-time path).
     * - UNKNOWN -> DELIVERED with [OutgoingSmsPart.lateReconciled]: a part
     *   finalized as ambiguous (sender timeout/throw/Uncertain, or restored
     *   in-flight) that the carrier later confirms delivered is reconciled
     *   by the carrier's own report, never dropped. Delivery implies the
     *   carrier accepted the part, so the ambiguity is resolved.
     * - DELIVERED -> unchanged (duplicate reports are idempotent no-ops).
     * - QUEUED, SENDING, FAILED, SUBSCRIPTION_LOST -> unchanged: never
     *   dispatched, definitively refused, or lost parts cannot become
     *   delivered by report. An unknown part id returns [state] unchanged.
     */
    fun onDeliveryReport(
        state: OutgoingSmsState,
        partId: OutgoingSmsPartId,
    ): OutgoingSmsState {
        val part = state.part(partId) ?: return state
        return when (part.state) {
            OutgoingSmsPartState.SENT -> replace(state,
                part.copy(state = OutgoingSmsPartState.DELIVERED))
            OutgoingSmsPartState.UNKNOWN -> replace(state, part.copy(
                state = OutgoingSmsPartState.DELIVERED,
                failure = null,
                lateReconciled = true,
            ))
            else -> state
        }
    }

    /**
     * Apply a late carrier SENT (acceptance) report (issue #41 gate).
     *
     * Only an UNKNOWN part reconciles: it becomes SENT with
     * [OutgoingSmsPart.lateReconciled] set and its ambiguity failure
     * cleared — a late confirmation supersedes a timeout/uncertain
     * finalization, and the part is still never resent (dispatch already
     * happened exactly once). SENT and DELIVERED parts are unchanged
     * (duplicate/already-further reports no-op). QUEUED, SENDING, FAILED
     * and SUBSCRIPTION_LOST parts are unchanged: a report cannot invent
     * an acceptance for a part that was never dispatched or was
     * definitively refused. An unknown part id returns [state] unchanged.
     */
    fun onSentReport(
        state: OutgoingSmsState,
        partId: OutgoingSmsPartId,
    ): OutgoingSmsState {
        val part = state.part(partId) ?: return state
        if (part.state != OutgoingSmsPartState.UNKNOWN) return state
        return replace(state, part.copy(
            state = OutgoingSmsPartState.SENT,
            failure = null,
            lateReconciled = true,
        ))
    }

    /**
     * Apply a carrier SENT report that definitively refused the part (a
     * non-RESULT_OK sent broadcast; issue #41 late-report gate extension).
     *
     * Only an UNKNOWN part transitions: it becomes FAILED with
     * [OutgoingSmsFailure.SEND_FAILED] — a late refusal supersedes the
     * timeout/uncertain finalization exactly like the on-time path maps a
     * non-OK sent code through [SmsSendResult.Failed], and the failure
     * surfaces in part+message state instead of vanishing. The part is
     * never resent (dispatch already happened exactly once). SENT and
     * DELIVERED parts are unchanged (already accepted; a conflicting
     * duplicate report no-ops idempotently, a SENT report after DELIVERED
     * never downgrades). FAILED parts are unchanged (duplicate). QUEUED,
     * SENDING and SUBSCRIPTION_LOST parts are unchanged: a report cannot
     * invent or settle a refusal for a part that was never dispatched or
     * is already lost. An unknown part id returns [state] unchanged.
     */
    fun onSentRefusedReport(
        state: OutgoingSmsState,
        partId: OutgoingSmsPartId,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.SEND_FAILED,
    ): OutgoingSmsState {
        val part = state.part(partId) ?: return state
        if (part.state != OutgoingSmsPartState.UNKNOWN) return state
        return replace(state, part.copy(
            state = OutgoingSmsPartState.FAILED,
            failure = failure,
        ))
    }

    /**
     * Apply a carrier delivery-failure report (a non-RESULT_OK DELIVERED
     * broadcast; issue #41 late-report gate extension).
     *
     * - SENT -> FAILED with [OutgoingSmsFailure.DELIVERY_FAILED]: the part
     *   stops reading SENT-awaiting-delivery-forever and the failure
     *   surfaces in part+message state (category only).
     * - UNKNOWN -> FAILED with the same category: a late delivery-failure
     *   report settles the ambiguous part definitively not delivered;
     *   the failure surfaces instead of vanishing.
     * - DELIVERED -> unchanged: already delivered; a conflicting late
     *   failure report cannot undeliver it (duplicate no-op).
     * - FAILED -> unchanged (duplicate).
     * - QUEUED, SENDING, SUBSCRIPTION_LOST -> unchanged: terminal
     *   pre-dispatch states; a report cannot settle a part that was
     *   never dispatched or is already lost.
     * An unknown part id returns [state] unchanged.
     */
    fun onDeliveryFailedReport(
        state: OutgoingSmsState,
        partId: OutgoingSmsPartId,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.DELIVERY_FAILED,
    ): OutgoingSmsState {
        val part = state.part(partId) ?: return state
        return when (part.state) {
            OutgoingSmsPartState.SENT -> replace(state, part.copy(
                state = OutgoingSmsPartState.FAILED,
                failure = failure,
            ))
            OutgoingSmsPartState.UNKNOWN -> replace(state, part.copy(
                state = OutgoingSmsPartState.FAILED,
                failure = failure,
            ))
            else -> state
        }
    }

    /**
     * Explicit loss signal from a platform adapter. Queued and in-flight parts
     * bound to [subscriptionId] are retained as SUBSCRIPTION_LOST; sent,
     * delivered and failed parts are untouched.
     */
    fun onSubscriptionLost(
        state: OutgoingSmsState,
        subscriptionId: Int,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.SUBSCRIPTION_UNKNOWN,
    ): OutgoingSmsState {
        var current = state
        for (part in state.partsFor(subscriptionId)) {
            if (part.state == OutgoingSmsPartState.QUEUED ||
                part.state == OutgoingSmsPartState.SENDING
            ) {
                current = replace(current, part.copy(
                    state = OutgoingSmsPartState.SUBSCRIPTION_LOST,
                    failure = failure,
                ))
            }
        }
        return current
    }

    private fun fail(
        state: OutgoingSmsState,
        part: OutgoingSmsPart,
        failure: OutgoingSmsFailure,
    ): OutgoingDispatchStep {
        val failed = replace(state, part.copy(
            state = OutgoingSmsPartState.FAILED,
            failure = failure,
        ))
        return OutgoingDispatchStep(failed, failed.part(part.id),
            OutgoingDispatchOutcome.FAILED)
    }

    private fun unknown(
        state: OutgoingSmsState,
        part: OutgoingSmsPart,
    ): OutgoingDispatchStep {
        val unknown = replace(state, part.copy(
            state = OutgoingSmsPartState.UNKNOWN,
            failure = OutgoingSmsFailure.SENDER_UNCERTAIN,
        ))
        return OutgoingDispatchStep(unknown, unknown.part(part.id),
            OutgoingDispatchOutcome.UNKNOWN)
    }

    /**
     * Normalize a state being re-seeded after process death: any part
     * still SENDING was in flight when the process died, so its outcome
     * is unknowable and it becomes UNKNOWN (never resent). Every other
     * state is kept unchanged, including restored QUEUED parts, which
     * dispatch normally on their original binding. Applied by
     * [OutgoingSmsDispatcher] to its initial state; the snapshot decoder
     * applies the same mapping.
     */
    fun normalizeRestored(state: OutgoingSmsState): OutgoingSmsState {
        var current = state
        for (bound in state.partsBySubscription.values) {
            for (part in bound.values) {
                if (part.state == OutgoingSmsPartState.SENDING) {
                    current = replace(current, part.copy(
                        state = OutgoingSmsPartState.UNKNOWN,
                        failure = OutgoingSmsFailure.SENDER_UNCERTAIN,
                    ))
                }
            }
        }
        return current
    }

    private fun subscriptionLost(
        state: OutgoingSmsState,
        part: OutgoingSmsPart,
        failure: OutgoingSmsFailure,
    ): OutgoingDispatchStep {
        val lost = onSubscriptionLost(state, part.subscriptionId, failure)
        return OutgoingDispatchStep(lost, lost.part(part.id),
            OutgoingDispatchOutcome.SUBSCRIPTION_LOST)
    }

    private fun replace(
        state: OutgoingSmsState,
        part: OutgoingSmsPart,
    ): OutgoingSmsState {
        val bound = state.partsBySubscription[part.subscriptionId].orEmpty()
        return state.copy(partsBySubscription = state.partsBySubscription +
            (part.subscriptionId to (bound + (part.id to part))))
    }
}

/**
 * Thread-safe registry and driver for [OutgoingSmsDispatch]. Every operation
 * is serialized, and the sender is called while holding the lock, so one part
 * id can never be dispatched twice even from concurrent callers.
 */
class OutgoingSmsDispatcher(
    private val resolver: SmsSubscriptionResolver,
    private val eligibility: SmsEligibilityProvider,
    initialState: OutgoingSmsState = OutgoingSmsDispatch.initial(),
) {
    // Restart seam (issue #41): a caller that persists snapshot() across
    // process death re-seeds the dispatcher with it here. Restored SENT,
    // FAILED, SUBSCRIPTION_LOST and UNKNOWN parts are never resent — the
    // duplicate-dispatch guard refuses every non-QUEUED part; a restored
    // SENDING part was in flight at death and is normalized to UNKNOWN
    // (see OutgoingSmsDispatch.normalizeRestored), so it too is refused;
    // restored QUEUED parts dispatch normally on their original binding.
    private var state = OutgoingSmsDispatch.normalizeRestored(initialState)

    /** Part ids whose sender call is in progress; guards reentrant dispatch. */
    private val inFlight = mutableSetOf<OutgoingSmsPartId>()

    /** Queue one part; an already-known id is returned unchanged. */
    @Synchronized
    fun queue(part: OutgoingSmsPart): OutgoingSmsPart {
        val existing = state.part(part.id)
        if (existing != null) return existing
        state = OutgoingSmsDispatch.queue(state, part)
        return checkNotNull(state.part(part.id))
    }

    /**
     * Queue one multipart message atomically (part indexes follow [bodies]
     * order). If any part id is already known nothing is added and the
     * existing parts are returned.
     */
    @Synchronized
    fun queueMessage(
        messageId: String,
        subscriptionId: Int,
        bodies: List<String>,
    ): List<OutgoingSmsPart> {
        require(bodies.isNotEmpty()) { "a message needs at least one part" }
        val ids = bodies.indices.map { OutgoingSmsPartId(messageId, it) }
        if (ids.any { state.part(it) != null }) {
            return ids.mapNotNull { state.part(it) }
        }
        var queued = state
        for ((index, body) in bodies.withIndex()) {
            queued = OutgoingSmsDispatch.queue(queued,
                OutgoingSmsPart(ids[index], subscriptionId, body))
        }
        state = queued
        return ids.mapNotNull { state.part(it) }
    }

    @Synchronized
    fun dispatch(partId: OutgoingSmsPartId): OutgoingDispatchStep =
        dispatchLocked(partId)

    /**
     * Dispatch every queued part of a message in part order. A failed or
     * UNKNOWN part does not stop the others (parts are independent
     * segments, each with its own send); a subscription loss stops the
     * message because its remaining parts are no longer sendable.
     */
    @Synchronized
    fun dispatchMessage(messageId: String): List<OutgoingDispatchStep> {
        val steps = mutableListOf<OutgoingDispatchStep>()
        for (part in state.partsOfMessage(messageId)
            .filter { it.state == OutgoingSmsPartState.QUEUED }) {
            val step = dispatchLocked(part.id)
            steps += step
            if (step.outcome == OutgoingDispatchOutcome.SUBSCRIPTION_LOST) break
        }
        return steps
    }

    private fun dispatchLocked(partId: OutgoingSmsPartId): OutgoingDispatchStep {
        if (partId in inFlight) {
            return OutgoingDispatchStep(state, state.part(partId),
                OutgoingDispatchOutcome.ALREADY_DISPATCHED)
        }
        inFlight += partId
        try {
            val step = OutgoingSmsDispatch.dispatch(
                state, partId, eligibility, resolver)
            state = step.state
            return step
        } finally {
            inFlight -= partId
        }
    }

    @Synchronized
    fun onDeliveryReport(partId: OutgoingSmsPartId): OutgoingSmsPart? {
        state = OutgoingSmsDispatch.onDeliveryReport(state, partId)
        return state.part(partId)
    }

    /**
     * Apply a late carrier SENT report; see
     * [OutgoingSmsDispatch.onSentReport]. Returns the part after
     * reconciliation, or null when [partId] is unknown (state unchanged).
     */
    @Synchronized
    fun onSentReport(partId: OutgoingSmsPartId): OutgoingSmsPart? {
        state = OutgoingSmsDispatch.onSentReport(state, partId)
        return state.part(partId)
    }

    /**
     * Apply a carrier SENT report that definitively refused the part; see
     * [OutgoingSmsDispatch.onSentRefusedReport]. Returns the part after
     * the transition, or null when [partId] is unknown (state unchanged).
     */
    @Synchronized
    fun onSentRefusedReport(
        partId: OutgoingSmsPartId,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.SEND_FAILED,
    ): OutgoingSmsPart? {
        state = OutgoingSmsDispatch.onSentRefusedReport(state, partId, failure)
        return state.part(partId)
    }

    /**
     * Apply a carrier delivery-failure report; see
     * [OutgoingSmsDispatch.onDeliveryFailedReport]. Returns the part after
     * the transition, or null when [partId] is unknown (state unchanged).
     */
    @Synchronized
    fun onDeliveryFailedReport(
        partId: OutgoingSmsPartId,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.DELIVERY_FAILED,
    ): OutgoingSmsPart? {
        state = OutgoingSmsDispatch.onDeliveryFailedReport(state, partId, failure)
        return state.part(partId)
    }

    @Synchronized
    fun onSubscriptionLost(
        subscriptionId: Int,
        failure: OutgoingSmsFailure = OutgoingSmsFailure.SUBSCRIPTION_UNKNOWN,
    ) {
        state = OutgoingSmsDispatch.onSubscriptionLost(
            state, subscriptionId, failure)
    }

    @Synchronized
    fun part(id: OutgoingSmsPartId): OutgoingSmsPart? = state.part(id)

    @Synchronized
    fun partsFor(subscriptionId: Int): List<OutgoingSmsPart> =
        state.partsFor(subscriptionId)

    @Synchronized
    fun partsOfMessage(messageId: String): List<OutgoingSmsPart> =
        state.partsOfMessage(messageId)

    @Synchronized
    fun messageComplete(messageId: String): Boolean =
        state.messageComplete(messageId)

    @Synchronized
    fun messageRollup(messageId: String): OutgoingSmsMessageRollup =
        state.messageRollup(messageId)

    @Synchronized
    fun messageAwaitingDelivery(messageId: String): Boolean =
        state.messageAwaitingDelivery(messageId)

    @Synchronized
    fun snapshot(): OutgoingSmsState = state
}
