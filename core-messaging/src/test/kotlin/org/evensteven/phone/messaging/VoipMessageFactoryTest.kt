package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoipMessageFactoryTest {

    private fun idGen(): () -> String {
        var n = 0
        return { "gen-${++n}" }
    }

    @Test
    fun incomingBuildsNormalizedUnreadMessageWithGeneratedId() {
        val msg = VoipMessageFactory.incoming(
            accountId = "acc-1",
            remoteAddress = "sip:Alice@PBX.Local;transport=udp",
            remoteDisplayName = "  Alice  ",
            body = "hello",
            timestampMs = 1234L,
            newId = idGen(),
        )
        assertEquals("gen-1", msg.id)
        assertEquals("acc-1", msg.accountId)
        assertEquals("Alice@PBX.Local", msg.remoteAddress)
        assertEquals("Alice", msg.remoteDisplayName)
        assertEquals("hello", msg.body)
        assertEquals(VoipMessageDirection.INCOMING, msg.direction)
        assertEquals(VoipMessageStatus.RECEIVED, msg.status)
        assertEquals(VoipMessageTransport.SIP_SIMPLE, msg.transport)
        assertEquals(1234L, msg.timestampMs)
        assertFalse(msg.isRead)
        assertEquals(VoipMessageThreading.threadKeyOf("acc-1", "alice@pbx.local"), msg.threadKey)
    }

    @Test
    fun incomingPreservesExplicitIsReadTrue() {
        val msg = VoipMessageFactory.incoming(
            accountId = "acc-1",
            remoteAddress = "alice@pbx.local",
            remoteDisplayName = "Alice",
            body = "read elsewhere",
            timestampMs = 7L,
            newId = idGen(),
            isRead = true,
        )
        assertEquals(VoipMessageDirection.INCOMING, msg.direction)
        assertEquals(VoipMessageStatus.RECEIVED, msg.status)
        assertTrue(msg.isRead)
    }

    @Test
    fun externalIdWinsOverGenerator() {
        var called = false
        val next = { called = true; "gen" }
        val incoming = VoipMessageFactory.incoming(
            "acc-1", "100", "Bob", "hi",
            externalId = "ext-1", timestampMs = 1L, newId = next,
        )
        val outgoing = VoipMessageFactory.outgoing(
            "acc-1", "100", "Bob", "hi",
            externalId = "ext-2", timestampMs = 2L, newId = next,
        )
        assertEquals("ext-1", incoming.id)
        assertEquals("ext-2", outgoing.id)
        assertFalse(called)
    }

    @Test
    fun threadKeyIsAccountScopedAndCaseSensitiveOnlyInAccountPrefix() {
        val a1 = VoipMessageFactory.incoming("acc-1", "sip:Alice@PBX.Local", "Alice", "x", timestampMs = 1L, newId = idGen())
        val a2 = VoipMessageFactory.incoming("acc-1", "alice@pbx.local", "Alice", "x", timestampMs = 1L, newId = idGen())
        val b1 = VoipMessageFactory.incoming("acc-2", "alice@pbx.local", "Alice", "x", timestampMs = 1L, newId = idGen())
        assertEquals(a1.threadKey, a2.threadKey)
        assertNotEquals(a1.threadKey, b1.threadKey)
    }

    @Test
    fun blankDisplayNameFallsBackToNormalizedRemote() {
        val msg = VoipMessageFactory.incoming(
            "acc-1", "sip:100@pbx.local:5060", "   ", "x", timestampMs = 1L, newId = idGen(),
        )
        assertEquals("100@pbx.local", msg.remoteAddress)
        assertEquals("100@pbx.local", msg.remoteDisplayName)
    }

    @Test
    fun outgoingPreservesStatusTransportAndErrorDetail() {
        val msg = VoipMessageFactory.outgoing(
            accountId = "acc-1",
            remoteAddress = "100",
            remoteDisplayName = "Bob",
            body = "yo",
            status = VoipMessageStatus.FAILED,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
            errorDetail = "timeout",
            timestampMs = 99L,
            newId = idGen(),
        )
        assertEquals("gen-1", msg.id)
        assertEquals("100", msg.remoteAddress)
        assertEquals("Bob", msg.remoteDisplayName)
        assertEquals(VoipMessageDirection.OUTGOING, msg.direction)
        assertEquals(VoipMessageStatus.FAILED, msg.status)
        assertEquals(VoipMessageTransport.VOIP_SMS_GATEWAY, msg.transport)
        assertEquals("timeout", msg.errorDetail)
        assertEquals(99L, msg.timestampMs)
        assertTrue(msg.isRead)
    }

    @Test
    fun bareExtensionOutgoingSharesThreadWithFullUriIncomingViaThreading() {
        val outgoingKey = VoipMessageThreading.threadKeyOf("acc-1", "100", "pbx.local")
        val incoming = VoipMessageFactory.incoming(
            "acc-1", "sip:100@pbx.local:5060;transport=udp", "Bob", "in", timestampMs = 5L, newId = idGen(),
        )
        val outgoing = VoipMessageFactory.outgoing(
            "acc-1", "100", "Bob", "out", timestampMs = 6L, newId = idGen(),
        )
        assertEquals("acc-1|100@pbx.local", incoming.threadKey)
        assertEquals(incoming.threadKey, outgoingKey)
        // Bare-extension outgoing resolves to the same thread when domain-expanded.
        assertEquals(VoipMessageThreading.threadKeyOf("acc-1", outgoing.remoteAddress, "pbx.local"), incoming.threadKey)
    }
}
