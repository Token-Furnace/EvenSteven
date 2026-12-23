package org.evensteven.phone.messaging

import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinePortsTest {

    private val relay = MessageRelayConfig("https://relay.example", "t".repeat(32))
    private val topic = "https://ntfy.example/topic"

    private fun ports(
        tokens: Map<String, String> = emptyMap(),
        relays: Map<String, MessageRelayConfig> = emptyMap(),
        topics: Map<String, String> = emptyMap(),
        enabled: Boolean = true,
    ) = LinePorts(
        tokens = { tokens },
        relays = { relays },
        topics = { topics },
        didOf = { "2265550100" },
        accountOf = { SipAccount(id = it, displayName = "Line", username = "123456_phone", password = "x", domain = "voip.ms", enabled = enabled) },
    )

    @Test
    fun `a line with only a mailbox is fetched and does not send`() {
        val lines = ports(topics = mapOf("a" to topic))
        assertEquals(setOf("a"), lines.accounts())
        val port = lines.portOf("a")
        assertTrue(port is NtfyMailboxPort)
        assertFalse(port!!.canSend)
    }

    @Test
    fun `every kind of source puts its line in the sync list`() {
        val lines = ports(tokens = mapOf("t" to "k"), relays = mapOf("r" to relay), topics = mapOf("m" to topic))
        assertEquals(setOf("t", "r", "m"), lines.accounts())
        assertTrue(lines.portOf("t") is VoipMsDirectPort)
        assertTrue(lines.portOf("r") is RelayMessagePort)
        assertNull(lines.portOf("other"))
    }

    @Test
    fun `a token sends beside the mailbox and the relay goes before both`() {
        val both = ports(tokens = mapOf("a" to "k"), topics = mapOf("a" to topic)).portOf("a")
        assertTrue(both is MailboxCompositePort && both.canSend)
        val all = ports(mapOf("a" to "k"), mapOf("a" to relay), mapOf("a" to topic)).portOf("a")
        assertTrue(all is VoipMsDualPort)
        assertTrue(ports(relays = mapOf("a" to relay), topics = mapOf("a" to topic)).portOf("a") is RelayMessagePort)
    }

    @Test
    fun `a malformed topic leaves the token port and a disabled line has none`() {
        assertTrue(ports(tokens = mapOf("a" to "k"), topics = mapOf("a" to "bad")).portOf("a") is VoipMsDirectPort)
        assertNull(ports(topics = mapOf("a" to "bad")).portOf("a"))
        assertNull(ports(topics = mapOf("a" to topic), enabled = false).portOf("a"))
    }

    @Test
    fun `every port that reads a mailbox names it, without showing its address`() {
        val topics = mapOf("a" to topic)
        val alone = ports(topics = topics).portOf("a")!!.mailbox!!
        assertEquals("2265550100", alone.number)
        assertFalse(alone.key.contains("topic"))
        assertEquals(alone, ports(tokens = mapOf("a" to "k"), topics = topics).portOf("a")!!.mailbox)
        assertEquals(alone, ports(relays = mapOf("a" to relay), topics = topics).mailboxBesideRelay("a")!!.mailbox)
        assertNotEquals(alone.key, ports(topics = mapOf("a" to topic + "2")).portOf("a")!!.mailbox!!.key)
        assertNull(ports(relays = mapOf("a" to relay)).portOf("a")!!.mailbox)
    }

    @Test
    fun `mailbox and relay keep separate cursors`() {
        val mailbox = ports(topics = mapOf("a" to topic)).portOf("a")!!.cursorScope
        val composite = ports(tokens = mapOf("a" to "k"), topics = mapOf("a" to topic)).portOf("a")!!.cursorScope
        val relayOnly = ports(relays = mapOf("a" to relay)).portOf("a")!!.cursorScope
        val dual = ports(tokens = mapOf("a" to "k"), relays = mapOf("a" to relay)).portOf("a")!!.cursorScope
        assertEquals(mailbox, composite)
        assertEquals(relayOnly, dual)
        assertNotEquals(VoipMessageRepository.cursorKey("a", mailbox), VoipMessageRepository.cursorKey("a", relayOnly))
        assertEquals("the relay keeps the cursor it already has", "cursor:a", VoipMessageRepository.cursorKey("a", relayOnly))
    }

    @Test
    fun `a mailbox beside a relay is read too, and only then as a second source`() {
        val token = mapOf("a" to "k"); val relays = mapOf("a" to relay); val topics = mapOf("a" to topic)
        for (lines in listOf(ports(relays = relays, topics = topics), ports(token, relays, topics))) {
            val beside = lines.mailboxBesideRelay("a")
            assertTrue(beside is NtfyMailboxPort)
            assertNotEquals(lines.portOf("a")!!.cursorScope, beside!!.cursorScope)
        }
        assertNull("portOf reads it already", ports(topics = topics).mailboxBesideRelay("a"))
        assertNull("portOf reads it already", ports(token, topics = topics).mailboxBesideRelay("a"))
        assertNull(ports(relays = relays).mailboxBesideRelay("a"))
        assertNull(ports(relays = relays, topics = topics, enabled = false).mailboxBesideRelay("a"))
    }
}
