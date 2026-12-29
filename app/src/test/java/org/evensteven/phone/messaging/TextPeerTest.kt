package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TextPeerTest {
    private val saved = mapOf("sip:5550100@pbx.example" to "Ada Saved", "555-0101" to "Grace Saved")

    private fun conversation(
        address: String,
        shown: String,
        transport: VoipMessageTransport,
        threadKey: String = "a|$address",
    ) = VoipConversation(
        threadKey = threadKey, accountId = "a", remoteAddress = address, remoteDisplayName = shown,
        lastMessagePreview = "hi", lastTimestampMs = 1, unreadCount = 0, transport = transport,
    )

    private fun of(c: VoipConversation) = TextPeer.of(saved::get, c)

    @Test
    fun savedSipTexterReadsAsContactWithTheSentNameBesideIt() {
        val peer = of(conversation("sip:5550100@pbx.example", "Bob", VoipMessageTransport.SIP_SIMPLE))
        assertEquals("Ada Saved", peer.title)
        assertEquals("Bob", peer.sentName)
    }

    @Test
    fun unsavedSipTexterReadsAsNumberPlusSentName() {
        val peer = of(conversation("sip:5550102@pbx.example", "Bob", VoipMessageTransport.SIP_SIMPLE))
        assertEquals("5550102", peer.title)
        assertEquals("Bob", peer.sentName)
    }

    @Test
    fun theAddressFallbackIsNotASentName() {
        listOf("sip:5550102@pbx.example", "5550102@pbx.example", "5550102").forEach { fallback ->
            assertNull(of(conversation("sip:5550102@pbx.example", fallback, VoipMessageTransport.SIP_SIMPLE)).sentName)
        }
        val named = of(conversation("sip:alice@pbx.example", "alice", VoipMessageTransport.SIP_SIMPLE))
        assertEquals("alice@pbx.example", named.title)
        assertNull(named.sentName)
    }

    @Test
    fun simAndProviderTextsHaveNoSentName() {
        assertEquals("Grace Saved", of(conversation("555-0101", "555-0101", VoipMessageTransport.CARRIER_SMS)).title)
        val provider = of(conversation("555-0103", "Unknown sender", VoipMessageTransport.VOIP_SMS_GATEWAY))
        assertEquals("555-0103", provider.title)
        assertNull(provider.sentName)
    }

    @Test
    fun groupsNameEachSavedMember() {
        val group = "555-0101;555-0103"
        assertEquals("Grace Saved;555-0103", of(conversation(group, group, VoipMessageTransport.CARRIER_SMS)).title)
        assertEquals(
            "Grace Saved, 555-0103",
            of(conversation("555-0101", "555-0101, 555-0103", VoipMessageTransport.CARRIER_SMS, "mms:1")).title,
        )
        assertEquals("Grace Saved: hi", TextPeer.groupBody(saved::get, group, "555-0101: hi"))
        assertEquals("555-0103: hi", TextPeer.groupBody(saved::get, group, "555-0103: hi"))
        assertEquals("555-0101: hi", TextPeer.groupBody(saved::get, "555-0101", "555-0101: hi"))
    }
}
