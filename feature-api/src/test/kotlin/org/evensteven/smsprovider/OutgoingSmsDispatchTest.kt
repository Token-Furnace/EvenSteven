package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * State-machine tests for [OutgoingSmsDispatch] (issue #41): per-part
 * independence, fresh eligibility before every send, explicit-subscription
 * binding, retained lost parts, separate delivery tracking and the
 * duplicate-dispatch guard.
 */
class OutgoingSmsDispatchTest {

    private val resolver = FakeSubscriptionResolver()
    private val eligibility = FakeEligibility()
    private val dispatcher = OutgoingSmsDispatcher(resolver, eligibility)

    private fun sender(subscriptionId: Int = 1): FakeSender =
        FakeSender(subscriptionId).also { resolver.senders[subscriptionId] = it }

    private fun part(id: OutgoingSmsPartId): OutgoingSmsPart =
        checkNotNull(dispatcher.part(id))

    @Test
    fun readyEligibilitySendsTheQueuedPart() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.SENT, step.outcome)
        assertEquals(OutgoingSmsPartState.SENT, part(queued.id).state)
        assertEquals(listOf(queued.id), sender.sent.map { it.id })
        assertEquals(1, eligibility.checks)
    }

    @Test
    fun eligibilityRevokedBetweenQueueAndDispatchNeverCallsTheSender() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(0, eligibility.checks) // queue never consults eligibility
        eligibility.value = SmsEligibility.REVOKED

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.FAILED, step.outcome)
        assertEquals(OutgoingSmsPartState.FAILED, part(queued.id).state)
        assertEquals(OutgoingSmsFailure.INELIGIBLE, part(queued.id).failure)
        assertTrue(sender.sent.isEmpty())
        assertEquals(1, eligibility.checks)
    }

    @Test
    fun threePartMessageKeepsPartsIndependentWhenTheMiddleFails() {
        val sender = sender()
        sender.results += SmsSendResult.Sent
        sender.results += SmsSendResult.Failed
        sender.results += SmsSendResult.Sent
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b", "c"))

        val steps = dispatcher.dispatchMessage("m1")

        assertEquals(
            listOf(
                OutgoingDispatchOutcome.SENT,
                OutgoingDispatchOutcome.FAILED,
                OutgoingDispatchOutcome.SENT,
            ),
            steps.map { it.outcome },
        )
        assertEquals(OutgoingSmsPartState.SENT, part(queued[0].id).state)
        assertEquals(OutgoingSmsPartState.FAILED, part(queued[1].id).state)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, part(queued[1].id).failure)
        assertEquals(OutgoingSmsPartState.SENT, part(queued[2].id).state)
        assertFalse(dispatcher.messageComplete("m1"))
        assertEquals(3, sender.sent.size)
    }

    @Test
    fun subscriptionLossMidMessageRetainsRemainingPartsOnTheOldSubscription() {
        val sender = sender()
        // The subscription disappears after the first part is handed over.
        sender.onSend = { resolver.senders.remove(1) }
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b", "c"))

        val steps = dispatcher.dispatchMessage("m1")

        assertEquals(
            listOf(
                OutgoingDispatchOutcome.SENT,
                OutgoingDispatchOutcome.SUBSCRIPTION_LOST,
            ),
            steps.map { it.outcome },
        )
        assertEquals(OutgoingSmsPartState.SENT, part(queued[0].id).state)
        assertEquals(OutgoingSmsPartState.SUBSCRIPTION_LOST, part(queued[1].id).state)
        assertEquals(OutgoingSmsPartState.SUBSCRIPTION_LOST, part(queued[2].id).state)
        assertEquals(OutgoingSmsFailure.SUBSCRIPTION_UNKNOWN,
            part(queued[1].id).failure)
        // Retained under the original subscription, never re-targeted.
        assertEquals(3, dispatcher.partsFor(1).size)
        assertEquals(listOf(1, 1, 1), dispatcher.partsFor(1).map { it.subscriptionId })
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun deliveryReportTracksSeparatelyFromSent() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b"))
        dispatcher.dispatchMessage("m1")
        assertEquals(2, sender.sent.size)
        assertTrue(dispatcher.messageComplete("m1"))
        assertTrue(dispatcher.partsOfMessage("m1").all {
            it.state == OutgoingSmsPartState.SENT
        })

        val delivered = dispatcher.onDeliveryReport(queued[0].id)

        assertEquals(OutgoingSmsPartState.DELIVERED,
            checkNotNull(delivered).state)
        assertEquals(OutgoingSmsPartState.SENT, part(queued[1].id).state)
        // Delivery is per part and does not change sent-completion.
        assertTrue(dispatcher.messageComplete("m1"))
        assertEquals(1, dispatcher.partsOfMessage("m1").count {
            it.state == OutgoingSmsPartState.DELIVERED
        })
    }

    @Test
    fun deliveryReportCannotSkipTheSentState() {
        val queued = dispatcher.queueMessage("m1", 1, listOf("a")).single()

        val reported = dispatcher.onDeliveryReport(queued.id)

        assertEquals(OutgoingSmsPartState.QUEUED, checkNotNull(reported).state)
        assertFalse(checkNotNull(reported).lateReconciled)
    }

    // ------------------------------------------------ late reports (#41 gate)

    @Test
    fun lateSentReportReconcilesUnknownPartWithoutResend() {
        val sender = sender()
        sender.results += SmsSendResult.Uncertain
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.UNKNOWN,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            dispatcher.messageRollup("m1"))

        // Carrier later confirms acceptance: reconcile, flagged late.
        val reconciled = checkNotNull(dispatcher.onSentReport(queued.id))

        assertEquals(OutgoingSmsPartState.SENT, reconciled.state)
        assertEquals(true, reconciled.lateReconciled)
        assertEquals(null, reconciled.failure)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertTrue(dispatcher.messageComplete("m1"))
        // Reconciliation never resends: the part was dispatched exactly once.
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun lateDeliveryReportReconcilesUnknownPart() {
        val sender = sender()
        sender.error = IllegalStateException("carrier exploded")
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.UNKNOWN,
            dispatcher.dispatch(queued.id).outcome)

        val reconciled = checkNotNull(dispatcher.onDeliveryReport(queued.id))

        assertEquals(OutgoingSmsPartState.DELIVERED, reconciled.state)
        assertEquals(true, reconciled.lateReconciled)
        assertEquals(null, reconciled.failure)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun duplicateSentAndDeliveredReportsAreNoOps() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)

        val dupSent = checkNotNull(dispatcher.onSentReport(queued.id))
        assertEquals(OutgoingSmsPartState.SENT, dupSent.state)
        assertFalse(dupSent.lateReconciled)

        val delivered = checkNotNull(dispatcher.onDeliveryReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, delivered.state)
        assertFalse(delivered.lateReconciled)

        val dupDelivered = checkNotNull(dispatcher.onDeliveryReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, dupDelivered.state)
        assertFalse(dupDelivered.lateReconciled)

        // A SENT report after DELIVERED never downgrades.
        val lateSent = checkNotNull(dispatcher.onSentReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, lateSent.state)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun reportsForFailedPartAreIgnored() {
        val sender = sender()
        sender.results += SmsSendResult.Failed
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.FAILED,
            dispatcher.dispatch(queued.id).outcome)

        assertEquals(OutgoingSmsPartState.FAILED,
            checkNotNull(dispatcher.onSentReport(queued.id)).state)
        assertEquals(OutgoingSmsPartState.FAILED,
            checkNotNull(dispatcher.onDeliveryReport(queued.id)).state)
        assertFalse(part(queued.id).lateReconciled)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, part(queued.id).failure)
    }

    @Test
    fun sentReportForQueuedPartIsIgnored() {
        dispatcher.queueMessage("m1", 1, listOf("hello")).single()

        val reported = checkNotNull(dispatcher.onSentReport(
            OutgoingSmsPartId("m1", 0)))

        assertEquals(OutgoingSmsPartState.QUEUED, reported.state)
        assertFalse(reported.lateReconciled)
    }

    @Test
    fun duplicateDispatchOfTheSamePartIsRefused() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("a")).single()
        assertEquals(OutgoingDispatchOutcome.SENT,
            dispatcher.dispatch(queued.id).outcome)

        val duplicate = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            duplicate.outcome)
        assertEquals(OutgoingSmsPartState.SENT, part(queued.id).state)
        assertEquals(1, sender.sent.size)
        assertEquals(1, eligibility.checks)
    }

    @Test
    fun senderThrowBecomesUnknownAndIsNeverResent() {
        val sender = sender()
        sender.error = IllegalStateException("carrier exploded")
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.UNKNOWN, step.outcome)
        assertEquals(OutgoingSmsPartState.UNKNOWN, part(queued.id).state)
        assertEquals(OutgoingSmsFailure.SENDER_UNCERTAIN, part(queued.id).failure)
        assertFalse(part(queued.id).toString().contains("carrier exploded"))
        assertEquals(1, sender.sent.size)

        // Re-dispatch (duplicate tap) is refused: UNKNOWN excludes redispatch.
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(queued.id).outcome)
        assertTrue(dispatcher.dispatchMessage("m1").isEmpty())
        assertEquals(1, sender.sent.size)

        // Restart: still UNKNOWN, still never resent.
        val restarted = OutgoingSmsDispatcher(resolver, eligibility, dispatcher.snapshot())
        assertEquals(OutgoingSmsPartState.UNKNOWN, restarted.part(queued.id)?.state)
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            restarted.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            restarted.messageRollup("m1"))
        assertFalse(restarted.messageComplete("m1"))
    }

    @Test
    fun uncertainSenderResultBecomesUnknownAndIsNeverResent() {
        val sender = sender()
        sender.results += SmsSendResult.Uncertain
        sender.results += SmsSendResult.Sent // must never be consumed for this part
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.UNKNOWN, step.outcome)
        assertEquals(OutgoingSmsPartState.UNKNOWN, part(queued.id).state)
        assertEquals(OutgoingSmsFailure.SENDER_UNCERTAIN, part(queued.id).failure)
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun restoredSendingPartBecomesUnknownAndIsNeverResent() {
        val sender = sender()
        val sendingId = OutgoingSmsPartId("m1", 0)
        val sending = OutgoingSmsPart(
            sendingId, 1, "hello", OutgoingSmsPartState.SENDING)
        val restoredState = OutgoingSmsState(
            mapOf(1 to mapOf(sendingId to sending)))

        val restarted = OutgoingSmsDispatcher(resolver, eligibility, restoredState)

        assertEquals(OutgoingSmsPartState.UNKNOWN, restarted.part(sendingId)?.state)
        assertEquals(OutgoingSmsFailure.SENDER_UNCERTAIN,
            restarted.part(sendingId)?.failure)
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            restarted.dispatch(sendingId).outcome)
        assertTrue(sender.sent.isEmpty())
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            restarted.messageRollup("m1"))
    }

    @Test
    fun failedPlusDeliveredRollsUpToPartialFailure() {
        val sender = sender()
        sender.results += SmsSendResult.Sent
        sender.results += SmsSendResult.Failed
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b"))
        dispatcher.dispatchMessage("m1")
        dispatcher.onDeliveryReport(queued[0].id)

        assertEquals(OutgoingSmsPartState.DELIVERED, part(queued[0].id).state)
        assertEquals(OutgoingSmsPartState.FAILED, part(queued[1].id).state)
        assertEquals(OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            dispatcher.messageRollup("m1"))
        assertFalse(dispatcher.messageComplete("m1"))
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
        assertEquals(2, sender.sent.size)
    }

    @Test
    fun unknownPlusDeliveredRollsUpToHasUnknown() {
        val sender = sender()
        sender.results += SmsSendResult.Sent
        sender.results += SmsSendResult.Uncertain
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b"))
        dispatcher.dispatchMessage("m1")
        dispatcher.onDeliveryReport(queued[0].id)

        assertEquals(OutgoingSmsPartState.DELIVERED, part(queued[0].id).state)
        assertEquals(OutgoingSmsPartState.UNKNOWN, part(queued[1].id).state)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            dispatcher.messageRollup("m1"))
        assertFalse(dispatcher.messageComplete("m1"))
    }

    @Test
    fun sentWithoutDeliveryReportIsCompleteButAwaitingDelivery() {
        sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("a")).single()
        dispatcher.dispatch(queued.id)

        // Missing delivery report is not UNKNOWN: the part stays SENT.
        assertEquals(OutgoingSmsPartState.SENT, part(queued.id).state)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertTrue(dispatcher.messageComplete("m1"))
        assertTrue(dispatcher.messageAwaitingDelivery("m1"))

        dispatcher.onDeliveryReport(queued.id)

        assertEquals(OutgoingSmsPartState.DELIVERED, part(queued.id).state)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
    }

    @Test
    fun queuedAndSubscriptionLostRollups() {
        val queued = dispatcher.queueMessage("m1", 1, listOf("a")).single()

        assertEquals(OutgoingSmsMessageRollup.IN_PROGRESS,
            dispatcher.messageRollup("m1"))
        assertEquals(OutgoingSmsMessageRollup.IN_PROGRESS,
            dispatcher.messageRollup("missing"))

        dispatcher.onSubscriptionLost(1)

        assertEquals(OutgoingSmsPartState.SUBSCRIPTION_LOST, part(queued.id).state)
        assertEquals(OutgoingSmsMessageRollup.SUBSCRIPTION_LOST,
            dispatcher.messageRollup("m1"))
    }

    @Test
    fun reentrantDispatchWhileSendingIsRefused() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("a")).single()
        var inner: OutgoingDispatchStep? = null
        // The sender calls back into the dispatcher before its send returns.
        sender.onSend = { inner = dispatcher.dispatch(queued.id) }

        val outer = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.SENT, outer.outcome)
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            checkNotNull(inner).outcome)
        assertEquals(1, sender.sent.size)
        assertEquals(OutgoingSmsPartState.SENT, part(queued.id).state)
    }

    @Test
    fun unknownSubscriptionIsRefusedBeforeTheSender() {
        val other = sender(subscriptionId = 8)
        val queued = dispatcher.queueMessage("m1", 7, listOf("a")).single()

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.SUBSCRIPTION_LOST, step.outcome)
        assertEquals(OutgoingSmsPartState.SUBSCRIPTION_LOST, part(queued.id).state)
        assertEquals(OutgoingSmsFailure.SUBSCRIPTION_UNKNOWN,
            part(queued.id).failure)
        assertEquals(1, dispatcher.partsFor(7).size) // retained under the bound id
        assertTrue(dispatcher.partsFor(8).isEmpty())
        assertTrue(other.sent.isEmpty())
    }

    @Test
    fun changedSubscriptionIsNeverUsedForAnOldPart() {
        val replacement = FakeSender(subscriptionId = 2)
        // The resolver answers the old id with a sender bound to a new one.
        resolver.senders[1] = replacement
        val queued = dispatcher.queueMessage("m1", 1, listOf("a")).single()

        val step = dispatcher.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.SUBSCRIPTION_LOST, step.outcome)
        assertEquals(OutgoingSmsFailure.SUBSCRIPTION_CHANGED,
            part(queued.id).failure)
        assertTrue(replacement.sent.isEmpty())
    }

    // ---- restart: a restored snapshot must never resend a settled part ----

    @Test
    fun restartRestoredSentPartIsNeverResent() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.SENT, dispatcher.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)

        // Process restart: new dispatcher seeded from the persisted snapshot.
        val restarted = OutgoingSmsDispatcher(resolver, eligibility, dispatcher.snapshot())
        val step = restarted.dispatch(queued.id)

        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED, step.outcome)
        assertEquals(1, sender.sent.size) // no second carrier send
        assertEquals(OutgoingSmsPartState.SENT, restarted.part(queued.id)?.state)
    }

    @Test
    fun restartRestoredQueuedPartDispatchesExactlyOnce() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()

        val restarted = OutgoingSmsDispatcher(resolver, eligibility, dispatcher.snapshot())
        assertEquals(OutgoingDispatchOutcome.SENT, restarted.dispatch(queued.id).outcome)
        assertEquals(
            OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            restarted.dispatch(queued.id).outcome
        )
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun restartRestoredFailedPartStaysFailedAndIsNeverResent() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        eligibility.value = SmsEligibility.REVOKED
        assertEquals(OutgoingDispatchOutcome.FAILED, dispatcher.dispatch(queued.id).outcome)
        assertTrue(sender.sent.isEmpty())

        eligibility.value = SmsEligibility.READY
        val restarted = OutgoingSmsDispatcher(resolver, eligibility, dispatcher.snapshot())
        assertEquals(
            OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            restarted.dispatch(queued.id).outcome
        )
        assertTrue(sender.sent.isEmpty())
        assertEquals(OutgoingSmsPartState.FAILED, restarted.part(queued.id)?.state)
    }

    @Test
    fun restartRestoredSentPartAcceptsLateDeliveryReport() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)

        val restarted = OutgoingSmsDispatcher(resolver, eligibility, dispatcher.snapshot())
        restarted.onDeliveryReport(queued.id)

        assertEquals(OutgoingSmsPartState.DELIVERED, restarted.part(queued.id)?.state)
        assertTrue(restarted.messageComplete("m1"))
        assertEquals(1, sender.sent.size)
    }

    // J4b Steve case 1 at the carrier seam: part bodies reach the
    // sender byte-identical to the authored text (quotes, backslash,
    // emoji, authored zero-width char, trailing space). No id,
    // marker or hidden character is appended anywhere in the
    // dispatch machine; the platform divideMessage split upstream
    // of this seam is source-audited in the J4b FINDINGS.
    @Test
    fun partBodiesReachTheSenderByteIdentical() {
        val sender = sender()
        val bodies = listOf(
            " hi \"there\" \\ ",
            "emoji \uD83D\uDE00 zwsp\u200B end ",
        )
        dispatcher.queueMessage("byte-identical", 1, bodies)

        dispatcher.dispatchMessage("byte-identical")

        assertEquals(bodies, sender.sent.map { it.body })
    }

    // ------------------------- late failure reports (issue #41 gate extension)

    @Test
    fun lateRefusedSentReportSettlesUnknownPartWithoutResend() {
        val sender = sender()
        sender.results += SmsSendResult.Uncertain
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.UNKNOWN,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            dispatcher.messageRollup("m1"))

        // Carrier later refuses definitively: the failure surfaces instead of
        // vanishing, and the ambiguity is settled (never resent).
        val settled = checkNotNull(dispatcher.onSentRefusedReport(queued.id))

        assertEquals(OutgoingSmsPartState.FAILED, settled.state)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, settled.failure)
        assertFalse(settled.lateReconciled)
        assertEquals(OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            dispatcher.messageRollup("m1"))
        assertFalse(dispatcher.messageComplete("m1"))
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun refusedSentReportIsIdempotentOnSettledParts() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)
        assertEquals(OutgoingSmsPartState.SENT, part(queued.id).state)

        val duplicate = checkNotNull(dispatcher.onSentRefusedReport(queued.id))
        assertEquals(OutgoingSmsPartState.SENT, duplicate.state)
        assertFalse(duplicate.lateReconciled)
        assertEquals(1, sender.sent.size)

        dispatcher.onDeliveryReport(queued.id)
        val afterDelivered = checkNotNull(dispatcher.onSentRefusedReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, afterDelivered.state)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
    }

    @Test
    fun refusedSentReportOnFailedPartIsDuplicateNoOp() {
        val sender = sender()
        sender.results += SmsSendResult.Failed
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, part(queued.id).failure)

        val again = checkNotNull(dispatcher.onSentRefusedReport(queued.id))
        assertEquals(OutgoingSmsPartState.FAILED, again.state)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, again.failure)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun refusedSentReportOnPreDispatchPartsIsIgnored() {
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingSmsPartState.QUEUED, part(queued.id).state)

        val ignored = checkNotNull(dispatcher.onSentRefusedReport(queued.id))
        assertEquals(OutgoingSmsPartState.QUEUED, ignored.state)
        assertFalse(ignored.lateReconciled)

        dispatcher.onSubscriptionLost(1)
        val lost = checkNotNull(dispatcher.onSentRefusedReport(queued.id))
        assertEquals(OutgoingSmsPartState.SUBSCRIPTION_LOST, lost.state)
    }

    @Test
    fun refusedSentReportForUnknownPartChangesNothing() {
        dispatcher.queueMessage("m1", 1, listOf("hello"))
        val unknown = OutgoingSmsPartId("no-such-message", 0)

        val before = dispatcher.snapshot()
        val reported = dispatcher.onSentRefusedReport(unknown)
        assertEquals(null, reported)
        assertEquals(before, dispatcher.snapshot())
    }

    @Test
    fun deliveryFailedReportSurfacesFailureInsteadOfAwaitingForever() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)
        assertEquals(OutgoingSmsPartState.SENT, part(queued.id).state)
        assertTrue(dispatcher.messageAwaitingDelivery("m1"))

        val failed = checkNotNull(dispatcher.onDeliveryFailedReport(queued.id))

        assertEquals(OutgoingSmsPartState.FAILED, failed.state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, failed.failure)
        assertFalse(failed.lateReconciled)
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
        assertFalse(dispatcher.messageComplete("m1"))
        assertEquals(OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            dispatcher.messageRollup("m1"))
        assertEquals(1, sender.sent.size)
        // The failure never vanishes: a duplicate report no-ops idempotently.
        val dup = checkNotNull(dispatcher.onDeliveryFailedReport(queued.id))
        assertEquals(OutgoingSmsPartState.FAILED, dup.state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, dup.failure)
    }

    @Test
    fun deliveryFailedReportOnDeliveredPartNeverUndelivers() {
        val sender = sender()
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)
        dispatcher.onDeliveryReport(queued.id)
        assertEquals(OutgoingSmsPartState.DELIVERED, part(queued.id).state)

        val dup = checkNotNull(dispatcher.onDeliveryFailedReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, dup.state)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun lateDeliveryFailedReportSettlesUnknownPart() {
        val sender = sender()
        sender.results += SmsSendResult.Uncertain
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.UNKNOWN,
            dispatcher.dispatch(queued.id).outcome)

        val settled = checkNotNull(dispatcher.onDeliveryFailedReport(queued.id))

        assertEquals(OutgoingSmsPartState.FAILED, settled.state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, settled.failure)
        assertEquals(OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            dispatcher.messageRollup("m1"))
        assertEquals(1, sender.sent.size)
        // A later on-time acceptance report cannot resurrect delivery.
        val lateSent = checkNotNull(dispatcher.onSentReport(queued.id))
        assertEquals(OutgoingSmsPartState.FAILED, lateSent.state)
    }

    @Test
    fun deliveryFailedReportOnPreDispatchPartsIsIgnored() {
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingSmsPartState.QUEUED, part(queued.id).state)

        val ignored = checkNotNull(dispatcher.onDeliveryFailedReport(queued.id))
        assertEquals(OutgoingSmsPartState.QUEUED, ignored.state)
        assertFalse(ignored.lateReconciled)
    }

    @Test
    fun deliveryFailedReportForUnknownPartChangesNothing() {
        dispatcher.queueMessage("m1", 1, listOf("hello"))
        val unknown = OutgoingSmsPartId("no-such-message", 0)

        val before = dispatcher.snapshot()
        assertEquals(null, dispatcher.onDeliveryFailedReport(unknown))
        assertEquals(before, dispatcher.snapshot())
    }

    @Test
    fun multipartDeliveryFailureRollsUpToPartialFailurePerPart() {
        val sender = sender()
        sender.results += SmsSendResult.Sent
        sender.results += SmsSendResult.Sent
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b"))
        dispatcher.dispatchMessage("m1")
        dispatcher.onDeliveryReport(queued[1].id)

        dispatcher.onDeliveryFailedReport(queued[0].id)

        assertEquals(OutgoingSmsPartState.FAILED, part(queued[0].id).state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, part(queued[0].id).failure)
        assertEquals(OutgoingSmsPartState.DELIVERED, part(queued[1].id).state)
        assertEquals(OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            dispatcher.messageRollup("m1"))
        assertFalse(dispatcher.messageComplete("m1"))
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
        assertEquals(2, sender.sent.size)
    }

    @Test
    fun reorderedDeliveredBeforeSentKeepsIdempotentSemantics() {
        val sender = sender()
        sender.results += SmsSendResult.Uncertain
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)

        // DELIVERED (OK) before the late SENT: reconcile delivered first.
        val delivered = checkNotNull(dispatcher.onDeliveryReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, delivered.state)
        assertTrue(delivered.lateReconciled)
        // The late SENT after DELIVERED never downgrades (issue #474).
        val lateSent = checkNotNull(dispatcher.onSentReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, lateSent.state)
        // A conflicting late refusal no-ops on the delivered part.
        val refused = checkNotNull(dispatcher.onSentRefusedReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, refused.state)
        val failed = checkNotNull(dispatcher.onDeliveryFailedReport(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, failed.state)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun multipartLateReportsReconcileEveryPartAndTheMessageRollup() {
        val sender = sender()
        sender.results += SmsSendResult.Uncertain
        sender.results += SmsSendResult.Uncertain
        val queued = dispatcher.queueMessage("m1", 1, listOf("a", "b"))
        dispatcher.dispatchMessage("m1")
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            dispatcher.messageRollup("m1"))

        // Late carrier reports for every part, reordered.
        checkNotNull(dispatcher.onDeliveryReport(queued[1].id))
        checkNotNull(dispatcher.onSentReport(queued[0].id))
        checkNotNull(dispatcher.onSentReport(queued[1].id))

        assertEquals(OutgoingSmsPartState.SENT, part(queued[0].id).state)
        assertTrue(part(queued[0].id).lateReconciled)
        assertEquals(OutgoingSmsPartState.DELIVERED, part(queued[1].id).state)
        assertTrue(part(queued[1].id).lateReconciled)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        assertTrue(dispatcher.messageComplete("m1"))
        assertTrue(dispatcher.messageAwaitingDelivery("m1"))

        checkNotNull(dispatcher.onDeliveryReport(queued[0].id))
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
        assertEquals(2, sender.sent.size)
    }
}

/** Recording sender with per-call results and a hook that models mid-send loss. */
private class FakeSender(
    override val subscriptionId: Int,
) : OutgoingSmsSender {
    val sent = mutableListOf<OutgoingSmsPart>()
    val results = ArrayDeque<SmsSendResult>()
    var onSend: (() -> Unit)? = null
    var error: RuntimeException? = null

    override fun send(part: OutgoingSmsPart): SmsSendResult {
        sent += part
        onSend?.invoke()
        error?.let { throw it }
        return results.removeFirstOrNull() ?: SmsSendResult.Sent
    }
}

private class FakeSubscriptionResolver : SmsSubscriptionResolver {
    val senders = linkedMapOf<Int, OutgoingSmsSender>()

    override fun resolve(subscriptionId: Int): OutgoingSmsSender? =
        senders[subscriptionId]
}

private class FakeEligibility(
    var value: SmsEligibility = SmsEligibility.READY,
) : SmsEligibilityProvider {
    var checks = 0

    override fun current(): SmsEligibility {
        checks++
        return value
    }
}
