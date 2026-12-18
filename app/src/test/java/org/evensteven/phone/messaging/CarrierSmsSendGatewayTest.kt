package org.evensteven.phone.messaging

import org.evensteven.smsprovider.OutgoingDispatchOutcome
import org.evensteven.smsprovider.OutgoingSmsDispatcher
import org.evensteven.smsprovider.OutgoingSmsMessageRollup
import org.evensteven.smsprovider.OutgoingSmsPart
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
