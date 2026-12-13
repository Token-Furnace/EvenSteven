package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoipMessageTest {

    @Test
    fun normalizeRemoteAddressStripsSchemeAndUriParams() {
        assertEquals("alice@pbx.local", VoipMessageRepository.normalizeRemoteAddress("sip:alice@pbx.local"))
        assertEquals("100@100.64.0.5", VoipMessageRepository.normalizeRemoteAddress("SIPS:100@100.64.0.5;transport=tcp"))
        assertEquals("200", VoipMessageRepository.normalizeRemoteAddress("  200  "))
    }

    @Test
    fun threadKeyIsCaseInsensitiveAndScopedByAccount() {
        val k1 = VoipMessageRepository.threadKeyOf("acc-1", "sip:Alice@PBX.Local;transport=udp")
        val k2 = VoipMessageRepository.threadKeyOf("acc-1", "alice@pbx.local")
        val k3 = VoipMessageRepository.threadKeyOf("acc-2", "alice@pbx.local")

        assertEquals(k1, k2)
        assertNotEquals(k1, k3)
    }

    @Test
    fun outgoingBareExtensionAndIncomingFullSipUriShareSameThread() {
        val outgoingKey = VoipMessageRepository.threadKeyOf("acc-1", "100", "pbx.local")
        val incomingKey = VoipMessageRepository.threadKeyOf("acc-1", "sip:100@pbx.local:5060;transport=udp", "pbx.local")
        assertEquals(outgoingKey, incomingKey)
        assertEquals("100@pbx.local", VoipMessageRepository.canonicalizeRemoteAddress("100", "pbx.local"))
        assertEquals("100@pbx.local", VoipMessageRepository.canonicalizeRemoteAddress("sip:100@pbx.local:5060", "pbx.local"))
    }

    @Test
    fun sipMessageTargetValidationRejectsBlankAndWhitespace() {
        assertTrue(VoipMessageRepository.isValidSipMessageTarget("sip:100@pbx.local"))
        assertTrue(VoipMessageRepository.isValidSipMessageTarget("alice@example.com"))
        assertTrue(VoipMessageRepository.isValidSipMessageTarget("+15551234567"))
        assertFalse(VoipMessageRepository.isValidSipMessageTarget(""))
        assertFalse(VoipMessageRepository.isValidSipMessageTarget("   "))
        assertFalse(VoipMessageRepository.isValidSipMessageTarget("sip:"))
        assertFalse(VoipMessageRepository.isValidSipMessageTarget("alice @pbx.local"))
    }
}
