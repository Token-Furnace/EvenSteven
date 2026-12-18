package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoipMessageGatewayBindingTest {

    @Test
    fun unresolvedResolverFailsClosedWithCategoryOnlyReason() {
        val decision = VoipMessageGatewayBinding.decide(
            accountId = "acct-secret-42",
            recipient = "+15551234567",
        ) { _, _ -> null }

        assertTrue(decision is SubscriptionBindingDecision.Failed)
        val reason = (decision as SubscriptionBindingDecision.Failed).reason
        assertEquals(VoipMessageGatewayBinding.REASON_SUBSCRIPTION_UNRESOLVED, reason)
        assertFalse(reason.contains("acct-secret-42"))
        assertFalse(reason.contains("+15551234567"))
    }

    @Test
    fun resolvedResolverReturnsDispatchWithSubscriptionRef() {
        val expected = SubscriptionRef(subscriptionId = 7, slotIndex = 1)
        var seenAccountId: String? = null
        var seenRecipient: String? = null

        val decision = VoipMessageGatewayBinding.decide(
            accountId = "acct-1",
            recipient = "100@pbx.local",
        ) { accountId, recipient ->
            seenAccountId = accountId
            seenRecipient = recipient
            expected
        }

        assertEquals(SubscriptionBindingDecision.Dispatch(expected), decision)
        assertEquals("acct-1", seenAccountId)
        assertEquals("100@pbx.local", seenRecipient)
    }

    @Test
    fun throwingResolverFailsClosedWithCategoryOnlyReason() {
        val decision = VoipMessageGatewayBinding.decide(
            accountId = "acct-secret-42",
            recipient = "+15551234567",
        ) { _, _ -> throw IllegalStateException("boom acct-secret-42 +15551234567") }

        assertTrue(decision is SubscriptionBindingDecision.Failed)
        val reason = (decision as SubscriptionBindingDecision.Failed).reason
        assertEquals(VoipMessageGatewayBinding.REASON_SUBSCRIPTION_RESOLVER_ERROR, reason)
        assertFalse(reason.contains("acct-secret-42"))
        assertFalse(reason.contains("+15551234567"))
        assertFalse(reason.contains("boom"))
    }

    @Test
    fun resolvedBoundSendDelegatesToExistingSendPathUnchanged() {
        val adapter = RecordingAdapter(
            subscriptionResolver = { _, _ -> SubscriptionRef(subscriptionId = 3, slotIndex = 0) },
            result = VoipMessageSendResult.Dispatched("ext-9", "acct-1|thread"),
        )

        val result = adapter.sendMessageWithSubscription(
            accountId = "acct-1",
            recipient = "+15550001111",
            body = "hello",
        )

        assertEquals(VoipMessageSendResult.Dispatched("ext-9", "acct-1|thread"), result)
        assertEquals(1, adapter.sendCalls)
        assertEquals("acct-1", adapter.lastAccountId)
        assertEquals("+15550001111", adapter.lastRecipient)
        assertEquals("hello", adapter.lastBody)
    }

    @Test
    fun unresolvedBoundSendDoesNotInvokeExistingSendPath() {
        val adapter = RecordingAdapter(subscriptionResolver = { _, _ -> null })

        val result = adapter.sendMessageWithSubscription(
            accountId = "acct-1",
            recipient = "+15550001111",
            body = "hello",
        )

        assertEquals(
            VoipMessageSendResult.Failed(VoipMessageGatewayBinding.REASON_SUBSCRIPTION_UNRESOLVED),
            result,
        )
        assertEquals(0, adapter.sendCalls)
        assertNull(adapter.lastRecipient)
    }

    @Test
    fun throwingBoundSendDoesNotInvokeExistingSendPath() {
        val adapter = RecordingAdapter(subscriptionResolver = { _, _ -> throw RuntimeException("no provider") })

        val result = adapter.sendMessageWithSubscription(
            accountId = "acct-1",
            recipient = "+15550001111",
            body = "hello",
        )

        assertEquals(
            VoipMessageSendResult.Failed(VoipMessageGatewayBinding.REASON_SUBSCRIPTION_RESOLVER_ERROR),
            result,
        )
        assertEquals(0, adapter.sendCalls)
    }

    @Test
    fun defaultResolverIsNullAndLegacySendPathIsUnchanged() {
        val legacy = object : VoipMessageTransportAdapter {
            override val transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE
            override val id: String = "legacy"
            override fun canHandleAccount(accountId: String): Boolean = true
            override fun sendMessage(
                accountId: String,
                recipient: String,
                body: String,
            ): VoipMessageSendResult = VoipMessageSendResult.Dispatched("legacy-id", "legacy-thread")
        }

        assertNull(legacy.subscriptionResolver("acct-1", "+15550001111"))
        assertEquals(
            VoipMessageSendResult.Dispatched("legacy-id", "legacy-thread"),
            legacy.sendMessage("acct-1", "+15550001111", "hello"),
        )
        assertEquals(
            VoipMessageSendResult.Failed(VoipMessageGatewayBinding.REASON_SUBSCRIPTION_UNRESOLVED),
            legacy.sendMessageWithSubscription("acct-1", "+15550001111", "hello"),
        )
    }

    private class RecordingAdapter(
        override val subscriptionResolver: (String, String) -> SubscriptionRef?,
        private val result: VoipMessageSendResult =
            VoipMessageSendResult.Dispatched("ext-default", "thread-default"),
    ) : VoipMessageTransportAdapter {
        override val transport: VoipMessageTransport = VoipMessageTransport.VOIP_SMS_GATEWAY
        override val id: String = "recording"

        var sendCalls: Int = 0
        var lastAccountId: String? = null
        var lastRecipient: String? = null
        var lastBody: String? = null

        override fun canHandleAccount(accountId: String): Boolean = true

        override fun sendMessage(
            accountId: String,
            recipient: String,
            body: String,
        ): VoipMessageSendResult {
            sendCalls++
            lastAccountId = accountId
            lastRecipient = recipient
            lastBody = body
            return result
        }
    }
}
