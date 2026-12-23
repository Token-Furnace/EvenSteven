package org.evensteven.phone.messaging

import org.evensteven.smsprovider.OutgoingDispatchOutcome
import org.evensteven.smsprovider.OutgoingSmsDispatcher
import org.evensteven.smsprovider.OutgoingSmsFailure
import org.evensteven.smsprovider.OutgoingSmsMessageRollup
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.evensteven.smsprovider.OutgoingSmsPartState
import org.evensteven.smsprovider.SmsEligibility
import org.evensteven.smsprovider.SmsEligibilityProvider
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.evensteven.smsprovider.SmsSubscriptionResolver
import org.evensteven.smsprovider.SmsSendResult
import org.evensteven.smsprovider.OutgoingSmsSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierSmsSendGatewayTest {

    private val ref = SubscriptionRef(subscriptionId = 1, slotIndex = 0)

    private fun gateway(
        sender: RecordingSender,
        mappedId: (SubscriptionRef) -> Int? = { it.subscriptionId },
        selectionGate: ((SubscriptionRef) -> SmsSubscriptionEligibilityDecision)? = null,
    ): CarrierSmsSendGateway {
        val dispatcher = OutgoingSmsDispatcher(
            SmsSubscriptionResolver { id -> if (id == sender.subscriptionId) sender else null },
            SmsEligibilityProvider { SmsEligibility.READY },
        )
        return CarrierSmsSendGateway(dispatcher, mappedId, selectionGate)
    }

    private fun candidate(subscriptionId: Int) = SmsSubscriptionCandidate(
        subscriptionId = subscriptionId,
        slotIndex = subscriptionId,
        smsCapable = true,
        enabled = true,
    )

    @Test
    fun queueAndSendThroughMappedSubscription() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)

        val queued = gateway.queueMessage(ref, "m1", listOf("a", "b"))
        val sent = gateway.sendMessage(ref, "m1")

        assertEquals(CarrierSmsSendGate.Dispatch(1), queued)
        assertEquals(
            CarrierSmsSendOutcome.Attempted(
                subscriptionId = 1,
                outcomes = listOf(
                    OutgoingDispatchOutcome.SENT,
                    OutgoingDispatchOutcome.SENT,
                ),
                rollup = OutgoingSmsMessageRollup.COMPLETE,
            ),
            sent,
        )
        assertEquals(2, sender.sent.size)
    }

    @Test
    fun lostSubscriptionOnSendDispatchesNothingAndRetainsQueuedParts() {
        val sender = RecordingSender(1)
        var mapped: Int? = 1
        val gateway = gateway(sender, mappedId = { mapped })
        gateway.queueMessage(ref, "m1", listOf("a", "b"))

        mapped = null
        val blocked = gateway.sendMessage(ref, "m1")

        assertEquals(
            CarrierSmsSendOutcome.Blocked(CarrierSmsSendGate.SubscriptionLost),
            blocked,
        )
        assertTrue(sender.sent.isEmpty())
        // Draft retention: parts stay QUEUED under the original id.
        val retained = gateway.retainedParts("m1")
        assertEquals(2, retained.size)
        assertTrue(retained.all {
            it.state == OutgoingSmsPartState.QUEUED && it.subscriptionId == 1
        })
    }

    @Test
    fun changedSubscriptionOnSendDispatchesNothing() {
        val sender = RecordingSender(1)
        var mapped: Int? = 1
        val gateway = gateway(sender, mappedId = { mapped })
        gateway.queueMessage(ref, "m1", listOf("a"))

        mapped = 2 // a fresh selection would be required; never retarget
        val blocked = gateway.sendMessage(ref, "m1")

        assertEquals(
            CarrierSmsSendOutcome.Blocked(CarrierSmsSendGate.SubscriptionLost),
            blocked,
        )
        assertTrue(sender.sent.isEmpty())
        assertEquals(
            OutgoingSmsPartState.QUEUED,
            gateway.retainedParts("m1").single().state,
        )
    }

    @Test
    fun lostSubscriptionOnQueueQueuesNothing() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender, mappedId = { null })

        val gate = gateway.queueMessage(ref, "m1", listOf("a"))

        assertEquals(CarrierSmsSendGate.SubscriptionLost, gate)
        assertTrue(gateway.retainedParts("m1").isEmpty())
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun ambiguousSelectionGateBlocksQueueAndSend() {
        val sender = RecordingSender(1)
        val candidates = listOf(candidate(1), candidate(2))
        var decision: SmsSubscriptionEligibilityDecision =
            SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice(candidates)
        val gateway = gateway(sender, selectionGate = { decision })

        // Ambiguous at queue time: nothing is queued.
        assertEquals(
            CarrierSmsSendGate.NotEligible(decision),
            gateway.queueMessage(ref, "m1", listOf("a")),
        )
        assertTrue(gateway.retainedParts("m1").isEmpty())

        // Unique for this ref at queue time, ambiguous by send time:
        // nothing is dispatched and the queued part is retained.
        decision = SmsSubscriptionEligibilityDecision.UniqueEligible(candidate(1))
        assertEquals(
            CarrierSmsSendGate.Dispatch(1),
            gateway.queueMessage(ref, "m1", listOf("a")),
        )
        decision = SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice(candidates)
        assertEquals(
            CarrierSmsSendOutcome.Blocked(CarrierSmsSendGate.NotEligible(decision)),
            gateway.sendMessage(ref, "m1"),
        )
        assertTrue(sender.sent.isEmpty())
        assertEquals(
            OutgoingSmsPartState.QUEUED,
            gateway.retainedParts("m1").single().state,
        )
    }

    @Test
    fun staleAndNotReadyGatesBlockSend() {
        val sender = RecordingSender(1)
        var decision: SmsSubscriptionEligibilityDecision =
            SmsSubscriptionEligibilityDecision.SelectionStale(9)
        val gateway = gateway(sender, selectionGate = { decision })
        val queued = gateway.queueMessage(ref, "m1", listOf("a"))
        assertEquals(
            CarrierSmsSendGate.NotEligible(
                SmsSubscriptionEligibilityDecision.SelectionStale(9)),
            queued,
        )

        decision = SmsSubscriptionEligibilityDecision.NotReady(SmsEligibility.REVOKED)
        assertEquals(
            CarrierSmsSendGate.NotEligible(
                SmsSubscriptionEligibilityDecision.NotReady(SmsEligibility.REVOKED)),
            gateway.gate(ref),
        )
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun throwingResolverFailsClosedWithoutDispatch() {
        val sender = RecordingSender(1)
        val gateway = gateway(
            sender,
            mappedId = { throw IllegalStateException("boom +15550001") },
        )

        val gate = gateway.queueMessage(ref, "m1", listOf("a"))

        assertEquals(
            CarrierSmsSendGate.Failed(CarrierSmsSendGateway.REASON_RESOLVER_ERROR),
            gate,
        )
        assertTrue(gateway.retainedParts("m1").isEmpty())
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun unknownMessageAndEmptyBodiesFailClosed() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)

        assertEquals(
            CarrierSmsSendOutcome.Blocked(
                CarrierSmsSendGate.Failed(CarrierSmsSendGateway.REASON_UNKNOWN_MESSAGE)),
            gateway.sendMessage(ref, "missing"),
        )
        assertEquals(
            CarrierSmsSendGate.Failed(CarrierSmsSendGateway.REASON_EMPTY_MESSAGE),
            gateway.queueMessage(ref, "m1", emptyList()),
        )
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun uncertainPartIsNotResentThroughTheGateway() {
        val sender = RecordingSender(1)
        sender.results += SmsSendResult.Uncertain
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))

        val first = gateway.sendMessage(ref, "m1")
        val second = gateway.sendMessage(ref, "m1")

        assertEquals(
            CarrierSmsSendOutcome.Attempted(
                1,
                listOf(OutgoingDispatchOutcome.UNKNOWN),
                OutgoingSmsMessageRollup.HAS_UNKNOWN,
            ),
            first,
        )
        assertEquals(
            CarrierSmsSendOutcome.Attempted(
                1, emptyList(), OutgoingSmsMessageRollup.HAS_UNKNOWN),
            second,
        )
        assertEquals(1, sender.sent.size)
    }

    // ------------------------------------------------ late reports (#41 gate)

    @Test
    fun lateSentReportAfterUncertainReconcilesAtGateway() {
        val sender = RecordingSender(1)
        sender.results += SmsSendResult.Uncertain
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        val first = gateway.sendMessage(ref, "m1") as CarrierSmsSendOutcome.Attempted
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN, first.rollup)
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onSentReport(partId)

        val applied = outcome as CarrierSmsReportOutcome.AppliedLate
        assertEquals(OutgoingSmsPartState.SENT, applied.part.state)
        assertEquals(true, applied.part.lateReconciled)
        assertEquals(null, applied.part.failure)
        // Whole-message rollup now reads complete; still exactly one send.
        val again = gateway.sendMessage(ref, "m1") as CarrierSmsSendOutcome.Attempted
        assertEquals(OutgoingSmsMessageRollup.COMPLETE, again.rollup)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun lateDeliveryReportAfterUncertainReconcilesAtGateway() {
        val sender = RecordingSender(1)
        sender.results += SmsSendResult.Uncertain
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onDeliveryReport(partId)

        val applied = outcome as CarrierSmsReportOutcome.AppliedLate
        assertEquals(OutgoingSmsPartState.DELIVERED, applied.part.state)
        assertEquals(true, applied.part.lateReconciled)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun duplicateReportsAreNoOpsAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id

        val dupSent = gateway.onSentReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.SENT, dupSent.part.state)
        assertEquals(false, dupSent.part.lateReconciled)

        val applied = gateway.onDeliveryReport(partId) as CarrierSmsReportOutcome.Applied
        assertEquals(OutgoingSmsPartState.DELIVERED, applied.part.state)
        assertEquals(false, applied.part.lateReconciled)

        val dupDelivered =
            gateway.onDeliveryReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.DELIVERED, dupDelivered.part.state)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun unknownPartReportsChangeNothingAndCarryNoContent() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("secret body"))
        val unknownId = OutgoingSmsPartId("no-such-message", 0)

        assertEquals(
            CarrierSmsReportOutcome.UnknownPart, gateway.onSentReport(unknownId))
        assertEquals(
            CarrierSmsReportOutcome.UnknownPart, gateway.onDeliveryReport(unknownId))
        assertEquals(
            "unknown_part_report", CarrierSmsSendGateway.REASON_UNKNOWN_PART_REPORT)
        assertTrue(
            CarrierSmsReportOutcome.UnknownPart.toString()
                .contains("secret body").not())
        // Known parts untouched.
        assertEquals(
            OutgoingSmsPartState.QUEUED,
            gateway.retainedParts("m1").single().state)
    }

    @Test
    fun queuedPartReportsAreIgnoredAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onDeliveryReport(partId)

        val ignored = outcome as CarrierSmsReportOutcome.IgnoredTerminal
        assertEquals(OutgoingSmsPartState.QUEUED, ignored.part.state)
        assertEquals(false, ignored.part.lateReconciled)
        assertTrue(sender.sent.isEmpty())
    }

    // --------------------------- late failure reports (issue #41 gate extension)

    @Test
    fun onTimeSentReportForwardedToGatewayIsSafeDuplicateNoOp() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        val sent = gateway.sendMessage(ref, "m1") as CarrierSmsSendOutcome.Attempted
        assertEquals(OutgoingSmsMessageRollup.COMPLETE, sent.rollup)
        val partId = gateway.retainedParts("m1").single().id

        // The sender forwards the on-time SENT broadcast: must be a duplicate
        // no-op, never a second outcome or a resend.
        val outcome = gateway.onSentReport(partId)

        val duplicate = outcome as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.SENT, duplicate.part.state)
        assertEquals(false, duplicate.part.lateReconciled)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun lateRefusedSentReportAfterUncertainSettlesFailedAtGateway() {
        val sender = RecordingSender(1)
        sender.results += SmsSendResult.Uncertain
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onSentRefusedReport(partId)

        val applied = outcome as CarrierSmsReportOutcome.AppliedLate
        assertEquals(OutgoingSmsPartState.FAILED, applied.part.state)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, applied.part.failure)
        assertEquals(false, applied.part.lateReconciled)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun duplicateRefusedSentReportNoOpsAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id

        val duplicate = gateway.onSentRefusedReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.SENT, duplicate.part.state)
        assertEquals(false, duplicate.part.lateReconciled)

        gateway.onDeliveryReport(partId)
        val afterDelivered =
            gateway.onSentRefusedReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.DELIVERED, afterDelivered.part.state)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun refusedSentReportOnQueuedPartIsIgnoredTerminalAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onSentRefusedReport(partId)

        val ignored = outcome as CarrierSmsReportOutcome.IgnoredTerminal
        assertEquals(OutgoingSmsPartState.QUEUED, ignored.part.state)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun refusedAndFailedReportForUnknownPartCarryNothing() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("secret body"))
        val unknownId = OutgoingSmsPartId("no-such-message", 0)

        assertEquals(
            CarrierSmsReportOutcome.UnknownPart, gateway.onSentRefusedReport(unknownId))
        assertEquals(
            CarrierSmsReportOutcome.UnknownPart, gateway.onDeliveryFailedReport(unknownId))
        assertTrue(
            CarrierSmsReportOutcome.UnknownPart.toString()
                .contains("secret body").not())
        assertEquals(
            OutgoingSmsPartState.QUEUED,
            gateway.retainedParts("m1").single().state)
    }

    @Test
    fun deliveryFailedReportOnSentAppliedAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id
        assertTrue(gateway.retainedParts("m1").single().let {
            it.state == OutgoingSmsPartState.SENT
        })

        val outcome = gateway.onDeliveryFailedReport(partId)

        val applied = outcome as CarrierSmsReportOutcome.Applied
        assertEquals(OutgoingSmsPartState.FAILED, applied.part.state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, applied.part.failure)
        assertEquals(false, applied.part.lateReconciled)

        val duplicate =
            gateway.onDeliveryFailedReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.FAILED, duplicate.part.state)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun deliveryFailedReportOnDeliveredNeverUndeliversAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id
        gateway.onDeliveryReport(partId)

        val duplicate =
            gateway.onDeliveryFailedReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.DELIVERED, duplicate.part.state)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun lateDeliveryFailedReportAfterUncertainAppliedLateAtGateway() {
        val sender = RecordingSender(1)
        sender.results += SmsSendResult.Uncertain
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onDeliveryFailedReport(partId)

        val applied = outcome as CarrierSmsReportOutcome.AppliedLate
        assertEquals(OutgoingSmsPartState.FAILED, applied.part.state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, applied.part.failure)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun deliveryFailedReportOnQueuedPartIsIgnoredTerminalAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        val partId = gateway.retainedParts("m1").single().id

        val outcome = gateway.onDeliveryFailedReport(partId)

        val ignored = outcome as CarrierSmsReportOutcome.IgnoredTerminal
        assertEquals(OutgoingSmsPartState.QUEUED, ignored.part.state)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun multipartDeliveryFailureRollsUpPerPartAtGateway() {
        val sender = RecordingSender(1)
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a", "b"))
        gateway.sendMessage(ref, "m1")
        val parts = gateway.retainedParts("m1")
        gateway.onDeliveryReport(parts[1].id)

        gateway.onDeliveryFailedReport(parts[0].id)

        assertEquals(OutgoingSmsPartState.FAILED, gateway.retainedParts("m1")[0].state)
        assertEquals(
            OutgoingSmsFailure.DELIVERY_FAILED,
            gateway.retainedParts("m1")[0].failure)
        assertEquals(OutgoingSmsPartState.DELIVERED, gateway.retainedParts("m1")[1].state)
        assertEquals(2, sender.sent.size)
    }

    @Test
    fun reorderedReportsKeepIdempotentSemanticsAtGateway() {
        val sender = RecordingSender(1)
        sender.results += SmsSendResult.Uncertain
        val gateway = gateway(sender)
        gateway.queueMessage(ref, "m1", listOf("a"))
        gateway.sendMessage(ref, "m1")
        val partId = gateway.retainedParts("m1").single().id

        val delivered =
            gateway.onDeliveryReport(partId) as CarrierSmsReportOutcome.AppliedLate
        assertEquals(OutgoingSmsPartState.DELIVERED, delivered.part.state)
        assertEquals(true, delivered.part.lateReconciled)

        val lateSent =
            gateway.onSentReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.DELIVERED, lateSent.part.state)

        val refused =
            gateway.onSentRefusedReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.DELIVERED, refused.part.state)

        val failed =
            gateway.onDeliveryFailedReport(partId) as CarrierSmsReportOutcome.Duplicate
        assertEquals(OutgoingSmsPartState.DELIVERED, failed.part.state)
        assertEquals(1, sender.sent.size)
    }

    private class RecordingSender(
        override val subscriptionId: Int,
    ) : OutgoingSmsSender {
        val sent = mutableListOf<OutgoingSmsPart>()
        val results = ArrayDeque<SmsSendResult>()

        override fun send(part: OutgoingSmsPart): SmsSendResult {
            sent += part
            return results.removeFirstOrNull() ?: SmsSendResult.Sent
        }
    }
}
