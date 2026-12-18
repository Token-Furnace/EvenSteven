package org.evensteven.smsprovider

/**
 * Pure outgoing MMS send state machine (issue #42), mirroring
 * [OutgoingSmsDispatch] (issue #41).
 *
 * An MMS is sent as one whole message: parts are not split into independent
 * dispatches the way SMS parts are. The message is bound to an explicit
 * subscription id when queued and is only ever dispatched through that id. A
 * subscription that changed or disappeared never re-targets the message: it
 * is retained as [OutgoingMmsMessageState.SUBSCRIPTION_LOST] under the
 * original id.
 *
 * No Android imports: the eligibility provider is the #41
 * [SmsEligibilityProvider], and the subscription resolver and sender are
 * injected interfaces, so the core is JVM-testable. The sender owns the MMS
 * API; nothing here imports SmsManager or an MMS stack.
 *
 * This module has no log channel, so nothing here logs. Failures are recorded
 * as an [MmsFailure] category only: no recipient, subject, part text,
 * locator, subscription number or exception message is stored or formatted.
 */

/** Identity of one outgoing MMS message; stable across every state change. */
data class OutgoingMmsMessageId(val value: String) {
    init {
        require(value.isNotBlank()) { "message id must not be blank" }
    }
}

/**
 * Whole-message state machine:
 *
 * ```
 * QUEUED -> SENDING -> SENT
 *                  \-> FAILED
 *                  \-> UNKNOWN
 *                  \-> SUBSCRIPTION_LOST
 * ```
 *
 * [SENDING] is in flight only. [SENT] means the carrier accepted the message.
 * Delivery and read receipts are not states: they are tracked separately in
 * [MmsReports], because a receipt never changes whether the carrier accepted
 * the message. [FAILED] is terminal for the automatic machine: nothing is
 * retried implicitly, because a retry could duplicate a send whose outcome is
 * unknown. [SUBSCRIPTION_LOST] is terminal-ish: the message stays in the
 * registry under its original subscription id for inspection and an explicit
 * future retry; it is never re-targeted to another subscription.
 *
 * [UNKNOWN] mirrors the SMS rule (issue #41): the sender threw, returned
 * [MmsSendResult.Uncertain], or the message was restored from an in-flight
 * [SENDING] after process death. Acceptance is ambiguous, so the message
 * is terminal for the automatic machine and is never automatically resent.
 */
enum class OutgoingMmsMessageState {
    QUEUED,
    SENDING,
    SENT,
    FAILED,
    UNKNOWN,
    SUBSCRIPTION_LOST;

    /** Whether the carrier accepted this whole message. */
    val wasSent: Boolean
        get() = this == SENT
}

/**
 * Delivery and read receipts, tracked separately from the send state. A read
 * report implies the message was delivered, hence the invariant; the dispatch
 * functions only ever set them in that order.
 */
data class MmsReports(
    val delivered: Boolean = false,
    val read: Boolean = false,
) {
    init {
        require(!read || delivered) { "a read report implies delivery" }
    }
}

/**
 * One outgoing MMS message. [headers] and [parts] are carried for the sender
 * but are not printed by [toString] beyond their counts; their own
 * [toString] overrides never print text or the subject.
 */
data class OutgoingMmsMessage(
    val id: OutgoingMmsMessageId,
    val subscriptionId: Int,
    val headers: MmsHeaders,
    val parts: List<MmsPart>,
    val state: OutgoingMmsMessageState = OutgoingMmsMessageState.QUEUED,
    val failure: MmsFailure? = null,
    val reports: MmsReports = MmsReports(),
) {
    init {
        require(subscriptionId >= 0) { "subscription id must not be negative" }
    }

    override fun toString(): String =
        "OutgoingMmsMessage(id=$id, subscriptionId=$subscriptionId, " +
            "partCount=${parts.size}, state=$state, failure=$failure, " +
            "delivered=${reports.delivered}, read=${reports.read})"
}

/** Result of one whole-message send; no exception text crosses this boundary. */
sealed interface MmsSendResult {
    /** The carrier definitively accepted the whole message. */
    data object Sent : MmsSendResult

    /** The carrier definitively did not accept the whole message. */
    data object Failed : MmsSendResult

    /**
     * Acceptance is ambiguous; the message becomes UNKNOWN and is never
     * automatically resent. Senders must use this — or throw — instead of
     * [Failed] whenever acceptance cannot be ruled out.
     */
    data object Uncertain : MmsSendResult
}

/**
 * One whole-message MMS send permanently bound to [subscriptionId].
 * Implemented by the Android adapter (for example the platform MMS stack on
 * that subscription) and faked in JVM tests. The message is handed over
 * intact: the sender never splits it into parts.
 */
interface OutgoingMmsSender {
    /** The explicit subscription this sender may send on. */
    val subscriptionId: Int

    /** Send the whole message; must not switch to another subscription. */
    fun send(message: OutgoingMmsMessage): MmsSendResult
}

/**
 * Resolves an explicit subscription id to its MMS sender; null when unknown
 * or gone. Mirrors the #41 [SmsSubscriptionResolver] shape because that
 * resolver is typed to [OutgoingSmsSender].
 */
fun interface MmsSubscriptionResolver {
    fun resolve(subscriptionId: Int): OutgoingMmsSender?
}

/**
 * Registry of outgoing MMS messages keyed by the explicit subscription id
 * each message is bound to. Messages are never dropped: failed and lost
 * messages stay here for inspection and an explicit retry.
 */
data class OutgoingMmsState(
    val messagesBySubscription: Map<Int, Map<OutgoingMmsMessageId, OutgoingMmsMessage>> =
        emptyMap(),
) {
    fun message(id: OutgoingMmsMessageId): OutgoingMmsMessage? =
        messagesBySubscription.values.asSequence()
            .flatMap { it.values.asSequence() }
            .firstOrNull { it.id == id }

    fun messagesFor(subscriptionId: Int): List<OutgoingMmsMessage> =
        messagesBySubscription[subscriptionId]?.values?.toList().orEmpty()

    fun messageSent(id: OutgoingMmsMessageId): Boolean =
        message(id)?.state?.wasSent == true
}

/** What one [OutgoingMmsDispatch.dispatch] attempt did. */
enum class OutgoingMmsDispatchOutcome {
    /** The sender accepted the whole message: state SENT. */
    SENT,

    /** The message ended FAILED (ineligible, invalid or a definitive sender failure). */
    FAILED,

    /** The message ended UNKNOWN; acceptance is ambiguous and it is never resent. */
    UNKNOWN,

    /** The message ended SUBSCRIPTION_LOST and is retained. */
    SUBSCRIPTION_LOST,

    /** The message id was never queued; nothing was dispatched. */
    UNKNOWN_MESSAGE,

    /** The message was not QUEUED (duplicate dispatch); nothing was dispatched. */
    ALREADY_DISPATCHED,
}

data class OutgoingMmsDispatchStep(
    val state: OutgoingMmsState,
    val message: OutgoingMmsMessage?,
    val outcome: OutgoingMmsDispatchOutcome,
)

object OutgoingMmsDispatch {

    fun initial(): OutgoingMmsState = OutgoingMmsState()

    /** Queue one whole message. An already-known message id is kept unchanged. */
    fun queue(
        state: OutgoingMmsState,
        message: OutgoingMmsMessage,
    ): OutgoingMmsState {
        require(message.state == OutgoingMmsMessageState.QUEUED) {
            "only a queued message can be queued"
        }
        if (state.message(message.id) != null) return state
        val bound = state.messagesBySubscription[message.subscriptionId].orEmpty()
        return state.copy(messagesBySubscription = state.messagesBySubscription +
            (message.subscriptionId to (bound + (message.id to message))))
    }

    /**
     * Dispatch one whole message exactly once.
     *
     * Order: duplicate guard, cap validation, fresh eligibility, subscription
     * resolution, sender. An invalid or ineligible message becomes FAILED and
     * the sender is never called. The bound subscription is resolved again:
     * unknown or changed means SUBSCRIPTION_LOST and every still-dispatchable
     * message of that subscription is retained as lost under its original id.
     */
    fun dispatch(
        state: OutgoingMmsState,
        messageId: OutgoingMmsMessageId,
        eligibility: SmsEligibilityProvider,
        resolver: MmsSubscriptionResolver,
        limits: MmsLimits,
    ): OutgoingMmsDispatchStep {
        val message = state.message(messageId) ?: return OutgoingMmsDispatchStep(
            state, null, OutgoingMmsDispatchOutcome.UNKNOWN_MESSAGE)
        // Duplicate dispatch guard: one message id is dispatched at most once,
        // including while its first send is still in flight.
        if (message.state != OutgoingMmsMessageState.QUEUED) {
            return OutgoingMmsDispatchStep(
                state, message, OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED)
        }
        val validation = validateMms(message.parts, message.headers, limits)
        if (!validation.isValid) {
            return fail(
                state,
                message,
                checkNotNull(validation.primaryFailure),
            )
        }
        if (eligibility.current() != SmsEligibility.READY) {
            return fail(state, message, MmsFailure.INELIGIBLE)
        }
        val sender = resolver.resolve(message.subscriptionId)
            ?: return subscriptionLost(
                state, message, MmsFailure.SUBSCRIPTION_UNKNOWN)
        // A resolver that answers for another subscription must never be
        // used: that would silently resend on the new subscription.
        if (sender.subscriptionId != message.subscriptionId) {
            return subscriptionLost(
                state, message, MmsFailure.SUBSCRIPTION_CHANGED)
        }
        val sending = replace(state,
            message.copy(state = OutgoingMmsMessageState.SENDING))
        val inFlight = sending.message(messageId) ?: message
        val result = try {
            sender.send(inFlight)
        } catch (_: RuntimeException) {
            // Category only: the exception message is never kept. A throw
            // is ambiguous — the carrier may already have accepted the
            // message — so it is UNKNOWN, never a definitive FAILED.
            return unknown(sending, inFlight)
        }
        return when (result) {
            MmsSendResult.Sent -> {
                val sent = replace(sending,
                    inFlight.copy(state = OutgoingMmsMessageState.SENT))
                OutgoingMmsDispatchStep(sent, sent.message(messageId),
                    OutgoingMmsDispatchOutcome.SENT)
            }
            MmsSendResult.Failed ->
                fail(sending, inFlight, MmsFailure.SEND_FAILED)
            MmsSendResult.Uncertain -> unknown(sending, inFlight)
        }
    }

    /**
     * Apply a carrier delivery report. Only an already-SENT message can become
     * delivered; a report for a queued, failed or lost message is ignored. A
     * repeated report is idempotent and never changes the send state.
     */
    fun onDeliveryReport(
        state: OutgoingMmsState,
        messageId: OutgoingMmsMessageId,
    ): OutgoingMmsState {
        val message = state.message(messageId) ?: return state
        if (message.state != OutgoingMmsMessageState.SENT) return state
        if (message.reports.delivered) return state
        return replace(state,
            message.copy(reports = message.reports.copy(delivered = true)))
    }

    /**
     * Apply a carrier read report. It is accepted only after the delivery
     * report, so a read report can never skip delivery; repeated reports are
     * idempotent and never change the send state.
     */
    fun onReadReport(
        state: OutgoingMmsState,
        messageId: OutgoingMmsMessageId,
    ): OutgoingMmsState {
        val message = state.message(messageId) ?: return state
        if (message.state != OutgoingMmsMessageState.SENT) return state
        if (!message.reports.delivered) return state
        if (message.reports.read) return state
        return replace(state,
            message.copy(reports = message.reports.copy(read = true)))
    }

    /**
     * Explicit loss signal from a platform adapter. Queued and in-flight
     * messages bound to [subscriptionId] are retained as SUBSCRIPTION_LOST;
     * sent and failed messages are untouched.
     */
    fun onSubscriptionLost(
        state: OutgoingMmsState,
        subscriptionId: Int,
        failure: MmsFailure = MmsFailure.SUBSCRIPTION_UNKNOWN,
    ): OutgoingMmsState {
        var current = state
        for (message in state.messagesFor(subscriptionId)) {
            if (message.state == OutgoingMmsMessageState.QUEUED ||
                message.state == OutgoingMmsMessageState.SENDING
            ) {
                current = replace(current, message.copy(
                    state = OutgoingMmsMessageState.SUBSCRIPTION_LOST,
                    failure = failure,
                ))
            }
        }
        return current
    }

    private fun fail(
        state: OutgoingMmsState,
        message: OutgoingMmsMessage,
        failure: MmsFailure,
    ): OutgoingMmsDispatchStep {
        val failed = replace(state, message.copy(
            state = OutgoingMmsMessageState.FAILED,
            failure = failure,
        ))
        return OutgoingMmsDispatchStep(failed, failed.message(message.id),
            OutgoingMmsDispatchOutcome.FAILED)
    }

    private fun unknown(
        state: OutgoingMmsState,
        message: OutgoingMmsMessage,
    ): OutgoingMmsDispatchStep {
        val unknown = replace(state, message.copy(
            state = OutgoingMmsMessageState.UNKNOWN,
            failure = MmsFailure.SENDER_UNCERTAIN,
        ))
        return OutgoingMmsDispatchStep(unknown, unknown.message(message.id),
            OutgoingMmsDispatchOutcome.UNKNOWN)
    }

    /**
     * Normalize a state being re-seeded after process death: any message
     * still SENDING was in flight when the process died, so its outcome
     * is unknowable and it becomes UNKNOWN (never resent). Mirrors
     * [OutgoingSmsDispatch.normalizeRestored].
     */
    fun normalizeRestored(state: OutgoingMmsState): OutgoingMmsState {
        var current = state
        for (bound in state.messagesBySubscription.values) {
            for (message in bound.values) {
                if (message.state == OutgoingMmsMessageState.SENDING) {
                    current = replace(current, message.copy(
                        state = OutgoingMmsMessageState.UNKNOWN,
                        failure = MmsFailure.SENDER_UNCERTAIN,
                    ))
                }
            }
        }
        return current
    }

    private fun subscriptionLost(
        state: OutgoingMmsState,
        message: OutgoingMmsMessage,
        failure: MmsFailure,
    ): OutgoingMmsDispatchStep {
        val lost = onSubscriptionLost(state, message.subscriptionId, failure)
        return OutgoingMmsDispatchStep(lost, lost.message(message.id),
            OutgoingMmsDispatchOutcome.SUBSCRIPTION_LOST)
    }

    private fun replace(
        state: OutgoingMmsState,
        message: OutgoingMmsMessage,
    ): OutgoingMmsState {
        val bound = state.messagesBySubscription[message.subscriptionId].orEmpty()
        return state.copy(messagesBySubscription = state.messagesBySubscription +
            (message.subscriptionId to (bound + (message.id to message))))
    }
}

/**
 * Thread-safe registry and driver for [OutgoingMmsDispatch]. Every operation
 * is serialized, and the sender is called while holding the lock, so one
 * message id can never be dispatched twice even from concurrent callers.
 */
class OutgoingMmsDispatcher(
    private val resolver: MmsSubscriptionResolver,
    private val eligibility: SmsEligibilityProvider,
    private val limits: MmsLimits,
    initialState: OutgoingMmsState = OutgoingMmsDispatch.initial(),
) {
    // Restart seam (issue #41, mirrored from OutgoingSmsDispatcher): a
    // caller that persists snapshot() across process death re-seeds the
    // dispatcher with it here. Restored settled messages are never resent —
    // the duplicate-dispatch guard refuses every non-QUEUED message; a
    // restored SENDING message is normalized to UNKNOWN (see
    // OutgoingMmsDispatch.normalizeRestored), so it too is refused.
    private var state = OutgoingMmsDispatch.normalizeRestored(initialState)

    /** Message ids whose sender call is in progress; guards reentrant dispatch. */
    private val inFlight = mutableSetOf<OutgoingMmsMessageId>()

    /** Queue one message; an already-known id is returned unchanged. */
    @Synchronized
    fun queue(message: OutgoingMmsMessage): OutgoingMmsMessage {
        val existing = state.message(message.id)
        if (existing != null) return existing
        state = OutgoingMmsDispatch.queue(state, message)
        return checkNotNull(state.message(message.id))
    }

    @Synchronized
    fun dispatch(messageId: OutgoingMmsMessageId): OutgoingMmsDispatchStep =
        dispatchLocked(messageId)

    private fun dispatchLocked(
        messageId: OutgoingMmsMessageId,
    ): OutgoingMmsDispatchStep {
        if (messageId in inFlight) {
            return OutgoingMmsDispatchStep(state, state.message(messageId),
                OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED)
        }
        inFlight += messageId
        try {
            val step = OutgoingMmsDispatch.dispatch(
                state, messageId, eligibility, resolver, limits)
            state = step.state
            return step
        } finally {
            inFlight -= messageId
        }
    }

    @Synchronized
    fun onDeliveryReport(messageId: OutgoingMmsMessageId): OutgoingMmsMessage? {
        state = OutgoingMmsDispatch.onDeliveryReport(state, messageId)
        return state.message(messageId)
    }

    @Synchronized
    fun onReadReport(messageId: OutgoingMmsMessageId): OutgoingMmsMessage? {
        state = OutgoingMmsDispatch.onReadReport(state, messageId)
        return state.message(messageId)
    }

    @Synchronized
    fun onSubscriptionLost(
        subscriptionId: Int,
        failure: MmsFailure = MmsFailure.SUBSCRIPTION_UNKNOWN,
    ) {
        state = OutgoingMmsDispatch.onSubscriptionLost(
            state, subscriptionId, failure)
    }

    @Synchronized
    fun message(id: OutgoingMmsMessageId): OutgoingMmsMessage? =
        state.message(id)

    @Synchronized
    fun messagesFor(subscriptionId: Int): List<OutgoingMmsMessage> =
        state.messagesFor(subscriptionId)

    @Synchronized
    fun messageSent(id: OutgoingMmsMessageId): Boolean =
        state.messageSent(id)

    @Synchronized
    fun snapshot(): OutgoingMmsState = state
}
