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
 */
enum class OutgoingSmsPartState {
    QUEUED,
    SENDING,
    SENT,
    DELIVERED,
    FAILED,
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

    /** The sender threw; only the category is kept, never the message. */
    SENDER_ERROR,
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
    data object Sent : SmsSendResult
    data object Failed : SmsSendResult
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
}

/** What one [OutgoingSmsDispatch.dispatch] attempt did. */
enum class OutgoingDispatchOutcome {
    /** The sender accepted the part: state SENT. */
    SENT,

    /** The part ended FAILED (ineligible, sender failure or sender error). */
    FAILED,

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
            // Category only: the exception message is never kept.
            return fail(sending, inFlight, OutgoingSmsFailure.SENDER_ERROR)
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
        }
    }

    /**
     * Apply a carrier delivery report. Only an already-SENT part can become
     * DELIVERED; a report for a queued, failed or lost part is ignored. A
     * repeated report is idempotent.
     */
    fun onDeliveryReport(
        state: OutgoingSmsState,
        partId: OutgoingSmsPartId,
    ): OutgoingSmsState {
        val part = state.part(partId) ?: return state
        if (part.state != OutgoingSmsPartState.SENT) return state
        return replace(state, part.copy(state = OutgoingSmsPartState.DELIVERED))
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
    // FAILED, SUBSCRIPTION_LOST and (uncertain) SENDING parts are never
    // resent — the duplicate-dispatch guard refuses every non-QUEUED part;
    // restored QUEUED parts dispatch normally on their original binding.
    private var state = initialState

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
     * Dispatch every queued part of a message in part order. A failed part
     * does not stop the others (parts are independent); a subscription loss
     * stops the message because its remaining parts are no longer sendable.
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
    fun snapshot(): OutgoingSmsState = state
}
