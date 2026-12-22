package org.evensteven.phone.ring

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #844 S25 silence echo: our own silenceRinger() callback (delivered 40-170 ms
 * later by Samsung/AOSP Telecom) must never be taken for a user silence, while
 * a real silence outside the window still wins. Retries re-arm the window.
 */
class RingSilenceEchoTest {

    private val token = "cell:cell_42"
    private val other = "sip:7"

    @Test
    fun silenceEchoWithinWindowIsIgnored() {
        val request = RingSilenceEcho.Request(token, requestedAtMs = 1_000)
        assertEquals(RingSilenceEcho.Verdict.ECHO, RingSilenceEcho.classify(token, request, 1_000))
        assertEquals(RingSilenceEcho.Verdict.ECHO, RingSilenceEcho.classify(token, request, 1_170))
        assertEquals(RingSilenceEcho.Verdict.ECHO, RingSilenceEcho.classify(token, request, 2_999))
    }

    @Test
    fun silenceAfterTheEchoWindowIsHonored() {
        val request = RingSilenceEcho.Request(token, requestedAtMs = 1_000)
        assertEquals(RingSilenceEcho.Verdict.USER, RingSilenceEcho.classify(token, request, 3_000))
    }

    @Test
    fun eachRetryRearmsTheEchoWindowForTheSameToken() {
        val first = RingSilenceEcho.Request(token, requestedAtMs = 1_000)
        assertEquals(RingSilenceEcho.Verdict.ECHO, RingSilenceEcho.classify(token, first, 1_100))
        val retry = RingSilenceEcho.Request(token, requestedAtMs = 1_700)
        assertEquals(RingSilenceEcho.Verdict.ECHO, RingSilenceEcho.classify(token, retry, 3_600))
    }

    @Test
    fun silenceForAnotherCallTokenIsHonored() {
        val request = RingSilenceEcho.Request(token, requestedAtMs = 1_000)
        assertEquals(RingSilenceEcho.Verdict.USER, RingSilenceEcho.classify(other, request, 1_100))
    }

    @Test
    fun silenceWithoutAMatchingOwnRequestIsHonored() {
        assertEquals(RingSilenceEcho.Verdict.USER, RingSilenceEcho.classify(token, null, 1_000))
        val request = RingSilenceEcho.Request(token, requestedAtMs = 1_000)
        assertEquals(RingSilenceEcho.Verdict.USER, RingSilenceEcho.classify(null, request, 1_100))
        // Bogus clock (callback "before" our request): honor it, silence wins.
        assertEquals(RingSilenceEcho.Verdict.USER, RingSilenceEcho.classify(token, request, 900))
    }
}
