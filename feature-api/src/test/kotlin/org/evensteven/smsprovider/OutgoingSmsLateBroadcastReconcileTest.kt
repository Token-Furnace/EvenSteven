package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Method-level reconcile test through [OutgoingSmsDispatcher] with a stub
 * [OutgoingSmsSender] that emits late carrier broadcasts after its send
 * already returned (seat job D2: the AndroidSmsSender receiver forwards
 * late SENT/DELIVERED broadcasts to the state machine; here the stub plays
 * the sender plus the late broadcast emitter).
 */
class OutgoingSmsLateBroadcastReconcileTest {

    private class FakeResolver : SmsSubscriptionResolver {
        val senders = linkedMapOf<Int, OutgoingSmsSender>()

        override fun resolve(subscriptionId: Int): OutgoingSmsSender? =
            senders[subscriptionId]
    }

    private class FakeEligibility : SmsEligibilityProvider {
        override fun current(): SmsEligibility = SmsEligibility.READY
    }

    private class LateBroadcastSender(
        override val subscriptionId: Int,
        private val dispatcher: OutgoingSmsDispatcher,
    ) : OutgoingSmsSender {
        val sent = mutableListOf<OutgoingSmsPart>()

        var result: SmsSendResult = SmsSendResult.Uncertain

        override fun send(part: OutgoingSmsPart): SmsSendResult {
            sent += part
            return result
        }

        fun emitLateSent(partId: OutgoingSmsPartId) {
            dispatcher.onSentReport(partId)
        }

        fun emitLateDelivered(partId: OutgoingSmsPartId) {
            dispatcher.onDeliveryReport(partId)
        }

        fun emitLateRefused(partId: OutgoingSmsPartId) {
            dispatcher.onSentRefusedReport(partId)
        }

        fun emitLateDeliveryFailed(partId: OutgoingSmsPartId) {
            dispatcher.onDeliveryFailedReport(partId)
        }
    }

    @Test
    fun lateSentBroadcastReconcilesUnknownPartExactlyOnce() {
        val resolver = FakeResolver()
        val eligibility = FakeEligibility()
        val dispatcher = OutgoingSmsDispatcher(resolver, eligibility)
        val sender = LateBroadcastSender(1, dispatcher).also {
            resolver.senders[1] = it
        }
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        assertEquals(OutgoingDispatchOutcome.UNKNOWN,
            dispatcher.dispatch(queued.id).outcome)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            dispatcher.messageRollup("m1"))

        sender.emitLateSent(queued.id)

        val part = checkNotNull(dispatcher.part(queued.id))
        assertEquals(OutgoingSmsPartState.SENT, part.state)
        assertTrue(part.lateReconciled)
        assertEquals(null, part.failure)
        assertEquals(OutgoingSmsMessageRollup.COMPLETE,
            dispatcher.messageRollup("m1"))
        // Exactly one send; re-dispatch refused; duplicate broadcast no-ops.
        assertEquals(1, sender.sent.size)
        assertEquals(OutgoingDispatchOutcome.ALREADY_DISPATCHED,
            dispatcher.dispatch(queued.id).outcome)
        sender.emitLateSent(queued.id)
        assertEquals(OutgoingSmsPartState.SENT, checkNotNull(dispatcher.part(queued.id)).state)
        assertTrue(checkNotNull(dispatcher.part(queued.id)).lateReconciled)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun lateDeliveredBroadcastReconcilesUnknownPartWithoutResend() {
        val resolver = FakeResolver()
        val eligibility = FakeEligibility()
        val dispatcher = OutgoingSmsDispatcher(resolver, eligibility)
        val sender = LateBroadcastSender(1, dispatcher).also {
            resolver.senders[1] = it
        }
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)

        sender.emitLateDelivered(queued.id)

        val part = checkNotNull(dispatcher.part(queued.id))
        assertEquals(OutgoingSmsPartState.DELIVERED, part.state)
        assertTrue(part.lateReconciled)
        assertEquals(1, sender.sent.size)
        sender.emitLateDelivered(queued.id)
        assertEquals(OutgoingSmsPartState.DELIVERED, checkNotNull(dispatcher.part(queued.id)).state)
    }

    @Test
    fun lateRefusedBroadcastSettlesUnknownPartWithoutResend() {
        val resolver = FakeResolver()
        val eligibility = FakeEligibility()
        val dispatcher = OutgoingSmsDispatcher(resolver, eligibility)
        val sender = LateBroadcastSender(1, dispatcher).also {
            resolver.senders[1] = it
        }
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)
        assertEquals(OutgoingSmsMessageRollup.HAS_UNKNOWN,
            dispatcher.messageRollup("m1"))

        sender.emitLateRefused(queued.id)

        val part = checkNotNull(dispatcher.part(queued.id))
        assertEquals(OutgoingSmsPartState.FAILED, part.state)
        assertEquals(OutgoingSmsFailure.SEND_FAILED, part.failure)
        assertFalse(part.lateReconciled)
        assertEquals(OutgoingSmsMessageRollup.PARTIAL_FAILURE,
            dispatcher.messageRollup("m1"))
        assertEquals(1, sender.sent.size)
        sender.emitLateRefused(queued.id)
        assertEquals(OutgoingSmsFailure.SEND_FAILED,
            checkNotNull(dispatcher.part(queued.id)).failure)
    }

    @Test
    fun lateDeliveryFailedBroadcastSurfacesFailureNotAwaitingForever() {
        val resolver = FakeResolver()
        val eligibility = FakeEligibility()
        val dispatcher = OutgoingSmsDispatcher(resolver, eligibility)
        val sender = LateBroadcastSender(1, dispatcher).also {
            resolver.senders[1] = it
        }
        sender.result = SmsSendResult.Sent
        val queued = dispatcher.queueMessage("m1", 1, listOf("hello")).single()
        dispatcher.dispatch(queued.id)
        assertTrue(dispatcher.messageAwaitingDelivery("m1"))

        sender.emitLateDeliveryFailed(queued.id)

        val part = checkNotNull(dispatcher.part(queued.id))
        assertEquals(OutgoingSmsPartState.FAILED, part.state)
        assertEquals(OutgoingSmsFailure.DELIVERY_FAILED, part.failure)
        assertFalse(dispatcher.messageAwaitingDelivery("m1"))
        assertEquals(1, sender.sent.size)
    }
}
