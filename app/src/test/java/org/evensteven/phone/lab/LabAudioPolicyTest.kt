package org.evensteven.phone.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #845 file-to-file app-level guards: while a lab session is armed for an
 * account nothing may ring, vibrate or open a local playback device, and
 * while a lab-fed call is active route requests are ignored. Call
 * eligibility (outgoing, echo 600 only) is covered by LabAudioGateTest.
 * Pure JVM.
 */
class LabAudioPolicyTest {

    @Test
    fun `echo target check shares the gate normalization`() {
        for (accepted in listOf("600", " 600 ", "6 00", "+600")) {
            assertTrue(accepted, LabAudioPolicy.isPbxEchoTarget(accepted))
        }
        for (refused in listOf("601", "+1600", "1600", "", "6001", "60 01")) {
            assertFalse(refused, LabAudioPolicy.isPbxEchoTarget(refused))
        }
    }

    @Test
    fun `ringback guard resolves the dialed target like the engine`() {
        val domain = "pbx.example"
        for (accepted in listOf("600", "tel:600", "sip:600@$domain", "sip:600@$domain;transport=tcp")) {
            assertTrue(accepted, LabAudioPolicy.isPbxEchoDialed(accepted, domain))
        }
        for (refused in listOf("601", "+1600", "6001", "sip:601@$domain", "")) {
            assertFalse(refused, LabAudioPolicy.isPbxEchoDialed(refused, domain))
        }
    }

    @Test
    fun `armed account ringing is suppressed, other accounts ring normally`() {
        assertTrue(LabAudioPolicy.incomingRingSuppressed(accountArmed = true))
        assertFalse(LabAudioPolicy.incomingRingSuppressed(accountArmed = false))
    }

    @Test
    fun `local playback is closed only while a lab call is active`() {
        assertTrue(LabAudioPolicy.localPlaybackAllowed(labActive = false))
        assertFalse(LabAudioPolicy.localPlaybackAllowed(labActive = true))
    }

    @Test
    fun `route requests are ignored only while a lab call is active`() {
        assertTrue(LabAudioPolicy.routeRequestIgnored(labActive = true))
        assertFalse(LabAudioPolicy.routeRequestIgnored(labActive = false))
    }
}
