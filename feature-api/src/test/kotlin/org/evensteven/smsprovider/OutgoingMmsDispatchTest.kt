package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * State-machine tests for [OutgoingMmsDispatch] (issue #42): whole-message
 * dispatch, fresh eligibility before every send, explicit-subscription
 * binding, retained lost messages, separate delivery/read tracking and the
 * duplicate/reentrant dispatch guards.
 */
class OutgoingMmsDispatchTest {

    private val resolver = FakeMmsResolver()
    private val eligibility = FakeMmsEligibility()
    private val limits = MmsLimits(
        maxMessageBytes = 1_000,
        maxPartBytes = 600,
        maxParts = 4,
    )
    private val dispatcher = OutgoingMmsDispatcher(resolver, eligibility, limits)

    private fun sender(subscriptionId: Int = 1): FakeMmsSender =
        FakeMmsSender(subscriptionId).also {
            resolver.senders[subscriptionId] = it
        }

    private fun textPart(size: Long = 10): MmsPart =
        MmsPart(MmsPartType.TEXT, "text/plain", size, text = "hello")

    private fun message(
        id: String = "m1",
        subscriptionId: Int = 1,
        parts: List<MmsPart> = listOf(textPart()),
        headers: MmsHeaders = MmsHeaders(listOf("recipient-1")),
    ): OutgoingMmsMessage = OutgoingMmsMessage(
        OutgoingMmsMessageId(id), subscriptionId, headers, parts)

    private fun messageId(value: String = "m1") = OutgoingMmsMessageId(value)

    private fun current(
        id: OutgoingMmsMessageId = messageId(),
    ): OutgoingMmsMessage = checkNotNull(dispatcher.message(id))

    @Test
    fun readyEligibilitySendsTheWholeMessageOnce() {
        val sender = sender()
        val queued = dispatcher.queue(
            message(parts = listOf(textPart(10), textPart(20))))

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.SENT, step.outcome)
        assertEquals(OutgoingMmsMessageState.SENT, current(queued.id).state)
        assertEquals(1, sender.sent.size)
        // The whole message, not one part per send.
        assertEquals(2, sender.sent.single().parts.size)
        assertEquals(OutgoingMmsMessageState.SENDING,
            sender.sent.single().state)
        assertEquals(1, eligibility.checks)
    }

    @Test
    fun restartRestoredSentMessageIsNeverResent() {
        val sender = sender()
        val queued = dispatcher.queue(message())
        assertEquals(OutgoingMmsDispatchOutcome.SENT, dispatcher.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)

        // Process restart: new dispatcher seeded from the persisted snapshot.
        val restarted =
            OutgoingMmsDispatcher(resolver, eligibility, limits, dispatcher.snapshot())
        val step = restarted.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED, step.outcome)
        assertEquals(1, sender.sent.size) // no second carrier send
        assertEquals(OutgoingMmsMessageState.SENT, restarted.message(queued.id)?.state)
    }

    @Test
    fun eligibilityRevokedBetweenQueueAndDispatchNeverCallsTheSender() {
        val sender = sender()
        val queued = dispatcher.queue(message())
        assertEquals(0, eligibility.checks) // queue never consults eligibility
        eligibility.value = SmsEligibility.REVOKED

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.FAILED, step.outcome)
        assertEquals(OutgoingMmsMessageState.FAILED, current(queued.id).state)
        assertEquals(MmsFailure.INELIGIBLE, current(queued.id).failure)
        assertTrue(sender.sent.isEmpty())
        assertEquals(1, eligibility.checks)
    }

    @Test
    fun messageSizeCapIsRefusedBeforeTheSender() {
        val sender = sender()
        // Every part fits the per-part cap; their sum does not fit the message.
        val queued = dispatcher.queue(
            message(parts = listOf(textPart(400), textPart(400), textPart(400))))

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.FAILED, step.outcome)
        assertEquals(OutgoingMmsMessageState.FAILED, current(queued.id).state)
        assertEquals(MmsFailure.MESSAGE_TOO_LARGE, current(queued.id).failure)
        assertTrue(sender.sent.isEmpty())
        // Local validation stopped it before eligibility was even consulted.
        assertEquals(0, eligibility.checks)
    }

    @Test
    fun partSizeCapIsRefusedBeforeTheSender() {
        val sender = sender()
        val queued = dispatcher.queue(message(parts = listOf(textPart(601))))

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.FAILED, step.outcome)
        assertEquals(MmsFailure.PART_TOO_LARGE, current(queued.id).failure)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun deliveryAndReadAreTrackedSeparatelyFromSent() {
        sender()
        val queued = dispatcher.queue(message())
        dispatcher.dispatch(queued.id)
        assertEquals(OutgoingMmsMessageState.SENT, current(queued.id).state)
        assertFalse(current(queued.id).reports.delivered)
        assertFalse(current(queued.id).reports.read)

        val delivered = checkNotNull(dispatcher.onDeliveryReport(queued.id))

        assertEquals(OutgoingMmsMessageState.SENT, delivered.state)
        assertTrue(delivered.reports.delivered)
        assertFalse(delivered.reports.read)

        val read = checkNotNull(dispatcher.onReadReport(queued.id))

        assertEquals(OutgoingMmsMessageState.SENT, read.state)
        assertTrue(read.reports.delivered)
        assertTrue(read.reports.read)
    }

    @Test
    fun readReportCannotSkipDelivery() {
        sender()
        val queued = dispatcher.queue(message())
        dispatcher.dispatch(queued.id)

        val readFirst = checkNotNull(dispatcher.onReadReport(queued.id))

        assertFalse(readFirst.reports.read)

        dispatcher.onDeliveryReport(queued.id)
        val readAfter = checkNotNull(dispatcher.onReadReport(queued.id))

        assertTrue(readAfter.reports.read)
    }

    @Test
    fun deliveryReportCannotSkipSent() {
        val queued = dispatcher.queue(message())

        val reported = checkNotNull(dispatcher.onDeliveryReport(queued.id))

        assertEquals(OutgoingMmsMessageState.QUEUED, reported.state)
        assertFalse(reported.reports.delivered)
    }

    @Test
    fun senderFailureIsRecordedAsACategory() {
        val sender = sender()
        sender.results += MmsSendResult.Failed
        val queued = dispatcher.queue(message())

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.FAILED, step.outcome)
        assertEquals(OutgoingMmsMessageState.FAILED, current(queued.id).state)
        assertEquals(MmsFailure.SEND_FAILED, current(queued.id).failure)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun senderExceptionBecomesUnknownCategoryOnly() {
        val sender = sender()
        sender.error = IllegalStateException("carrier exploded at +15550001")
        val queued = dispatcher.queue(message())

        val step = dispatcher.dispatch(queued.id)

        // A throw is ambiguous (the carrier may have accepted it), so the
        // message is UNKNOWN/SENDER_UNCERTAIN, never a definitive FAILED.
        assertEquals(OutgoingMmsDispatchOutcome.UNKNOWN, step.outcome)
        assertEquals(OutgoingMmsMessageState.UNKNOWN, current(queued.id).state)
        assertEquals(MmsFailure.SENDER_UNCERTAIN, current(queued.id).failure)
        assertFalse(current(queued.id).toString().contains("carrier exploded"))
        // And it is never resent.
        assertEquals(OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun uncertainSenderResultBecomesUnknown() {
        val sender = sender()
        sender.results += MmsSendResult.Uncertain
        val queued = dispatcher.queue(message())

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.UNKNOWN, step.outcome)
        assertEquals(OutgoingMmsMessageState.UNKNOWN, current(queued.id).state)
        assertEquals(MmsFailure.SENDER_UNCERTAIN, current(queued.id).failure)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun restoredSendingMessageBecomesUnknownAndIsNeverResent() {
        val sender = sender()
        val base = message()
        val sending = base.copy(state = OutgoingMmsMessageState.SENDING)
        val restoredState = OutgoingMmsState(
            mapOf(1 to mapOf(base.id to sending)))

        val restarted =
            OutgoingMmsDispatcher(resolver, eligibility, limits, restoredState)

        assertEquals(OutgoingMmsMessageState.UNKNOWN, restarted.message(base.id)?.state)
        assertEquals(MmsFailure.SENDER_UNCERTAIN, restarted.message(base.id)?.failure)
        assertEquals(OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED,
            restarted.dispatch(base.id).outcome)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun duplicateDispatchOfTheSameMessageIsRefused() {
        val sender = sender()
        val queued = dispatcher.queue(message())
        assertEquals(OutgoingMmsDispatchOutcome.SENT,
            dispatcher.dispatch(queued.id).outcome)

        val duplicate = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED,
            duplicate.outcome)
        assertEquals(OutgoingMmsMessageState.SENT, current(queued.id).state)
        assertEquals(1, sender.sent.size)
        assertEquals(1, eligibility.checks)
    }

    @Test
    fun reentrantDispatchWhileSendingIsRefused() {
        val sender = sender()
        val queued = dispatcher.queue(message())
        var inner: OutgoingMmsDispatchStep? = null
        // The sender calls back into the dispatcher before its send returns.
        sender.onSend = { inner = dispatcher.dispatch(queued.id) }

        val outer = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.SENT, outer.outcome)
        assertEquals(OutgoingMmsDispatchOutcome.ALREADY_DISPATCHED,
            checkNotNull(inner).outcome)
        assertEquals(1, sender.sent.size)
        assertEquals(OutgoingMmsMessageState.SENT, current(queued.id).state)
    }

    @Test
    fun unknownSubscriptionIsRefusedBeforeTheSender() {
        val other = sender(subscriptionId = 8)
        val queued = dispatcher.queue(message(subscriptionId = 7))

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.SUBSCRIPTION_LOST,
            step.outcome)
        assertEquals(OutgoingMmsMessageState.SUBSCRIPTION_LOST,
            current(queued.id).state)
        assertEquals(MmsFailure.SUBSCRIPTION_UNKNOWN,
            current(queued.id).failure)
        assertEquals(1, dispatcher.messagesFor(7).size) // retained under bound id
        assertTrue(dispatcher.messagesFor(8).isEmpty())
        assertTrue(other.sent.isEmpty())
    }

    @Test
    fun changedSubscriptionIsNeverUsedForAnOldMessage() {
        val replacement = FakeMmsSender(subscriptionId = 2)
        // The resolver answers the old id with a sender bound to a new one.
        resolver.senders[1] = replacement
        val queued = dispatcher.queue(message(subscriptionId = 1))

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingMmsDispatchOutcome.SUBSCRIPTION_LOST,
            step.outcome)
        assertEquals(MmsFailure.SUBSCRIPTION_CHANGED,
            current(queued.id).failure)
        assertTrue(replacement.sent.isEmpty())
    }

    @Test
    fun queuingTheSameIdKeepsTheFirstMessage() {
        val first = dispatcher.queue(message(parts = listOf(textPart(10))))

        val second = dispatcher.queue(message(parts = listOf(textPart(20))))

        assertEquals(first, second)
        assertEquals(1, dispatcher.messagesFor(1).size)
        assertEquals(10L, current(first.id).parts.single().sizeBytes)
    }

    @Test
    fun explicitSubscriptionLossRetainsQueuedMessagesUnderTheOldId() {
        val queued = dispatcher.queue(message())

        dispatcher.onSubscriptionLost(1)

        assertEquals(OutgoingMmsMessageState.SUBSCRIPTION_LOST,
            current(queued.id).state)
        assertEquals(MmsFailure.SUBSCRIPTION_UNKNOWN,
            current(queued.id).failure)
        assertEquals(1, dispatcher.messagesFor(1).size)
    }

    @Test
    fun dispatchOfAnUnknownMessageDoesNothing() {
        val step = dispatcher.dispatch(messageId("missing"))

        assertEquals(OutgoingMmsDispatchOutcome.UNKNOWN_MESSAGE, step.outcome)
        assertNull(step.message)
    }
}

/** Recording sender with per-call results and hooks for loss and errors. */
private class FakeMmsSender(
    override val subscriptionId: Int,
) : OutgoingMmsSender {
    val sent = mutableListOf<OutgoingMmsMessage>()
    val results = ArrayDeque<MmsSendResult>()
    var onSend: (() -> Unit)? = null
    var error: RuntimeException? = null

    override fun send(message: OutgoingMmsMessage): MmsSendResult {
        sent += message
        onSend?.invoke()
        error?.let { throw it }
        return results.removeFirstOrNull() ?: MmsSendResult.Sent
    }
}

private class FakeMmsResolver : MmsSubscriptionResolver {
    val senders = linkedMapOf<Int, OutgoingMmsSender>()

    override fun resolve(subscriptionId: Int): OutgoingMmsSender? =
        senders[subscriptionId]
}

private class FakeMmsEligibility(
    var value: SmsEligibility = SmsEligibility.READY,
) : SmsEligibilityProvider {
    var checks = 0

    override fun current(): SmsEligibility {
        checks++
        return value
    }
}
