package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct tests for the pure threading policy in :core-messaging (#18).
 *
 * Mirrors the cases in app's VoipMessageTest, which exercises the same
 * policy through VoipMessageRepository's delegating companion wrappers.
 * Testing the policy here directly guards it independently of the
 * SQLite store (two accounts must never share a threadKey).
 */
class VoipMessageThreadingTest {

    @Test
    fun normalizeRemoteAddressStripsSchemeAndUriParams() {
        assertEquals("alice@pbx.local", VoipMessageThreading.normalizeRemoteAddress("sip:alice@pbx.local"))
        assertEquals("100@100.64.0.5", VoipMessageThreading.normalizeRemoteAddress("SIPS:100@100.64.0.5;transport=tcp"))
        assertEquals("200", VoipMessageThreading.normalizeRemoteAddress("  200  "))
    }

    @Test
    fun normalizeRemoteAddressStripsSchemeInAnyLetterCase() {
        assertEquals("alice@pbx.local", VoipMessageThreading.normalizeRemoteAddress("SIP:alice@pbx.local"))
        assertEquals("alice@pbx.local", VoipMessageThreading.normalizeRemoteAddress("Sip:alice@pbx.local"))
        assertEquals("alice@pbx.local", VoipMessageThreading.normalizeRemoteAddress("sIp:alice@pbx.local"))
        assertEquals("100@100.64.0.5", VoipMessageThreading.normalizeRemoteAddress("Sips:100@100.64.0.5;transport=tcp"))
        assertEquals("100@100.64.0.5", VoipMessageThreading.normalizeRemoteAddress("sIPs:100@100.64.0.5"))
        assertEquals("alice@pbx.local", VoipMessageThreading.normalizeRemoteAddress("sip:alice@pbx.local"))
    }

    @Test
    fun threadKeyIsCaseInsensitiveAndScopedByAccount() {
        val k1 = VoipMessageThreading.threadKeyOf("acc-1", "sip:Alice@PBX.Local;transport=udp")
        val k2 = VoipMessageThreading.threadKeyOf("acc-1", "alice@pbx.local")
        val k3 = VoipMessageThreading.threadKeyOf("acc-2", "alice@pbx.local")

        assertEquals(k1, k2)
        assertNotEquals(k1, k3)
    }

    @Test
    fun outgoingBareExtensionAndIncomingFullSipUriShareSameThread() {
        val outgoingKey = VoipMessageThreading.threadKeyOf("acc-1", "100", "pbx.local")
        val incomingKey = VoipMessageThreading.threadKeyOf("acc-1", "sip:100@pbx.local:5060;transport=udp", "pbx.local")
        assertEquals(outgoingKey, incomingKey)
        assertEquals("100@pbx.local", VoipMessageThreading.canonicalizeRemoteAddress("100", "pbx.local"))
        assertEquals("100@pbx.local", VoipMessageThreading.canonicalizeRemoteAddress("sip:100@pbx.local:5060", "pbx.local"))
    }

    @Test
    fun sipMessageTargetValidationRejectsBlankAndWhitespace() {
        assertTrue(VoipMessageThreading.isValidSipMessageTarget("sip:100@pbx.local"))
        assertTrue(VoipMessageThreading.isValidSipMessageTarget("alice@example.com"))
        assertTrue(VoipMessageThreading.isValidSipMessageTarget("+15551234567"))
        assertFalse(VoipMessageThreading.isValidSipMessageTarget(""))
        assertFalse(VoipMessageThreading.isValidSipMessageTarget("   "))
        assertFalse(VoipMessageThreading.isValidSipMessageTarget("sip:"))
        assertFalse(VoipMessageThreading.isValidSipMessageTarget("alice @pbx.local"))
    }
}
