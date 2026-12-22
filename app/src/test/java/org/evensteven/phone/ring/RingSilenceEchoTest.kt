package org.evensteven.phone.ring

import org.evensteven.phone.ring.RingSilenceEcho.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #844: our own silenceRinger() echo must not mute the ring; a user press must. */
class RingSilenceEchoTest {

    private val echo = RingSilenceEcho()

    @Test
    fun oneRequestExcusesExactlyOneCallback() {
        echo.onRequest(1_000)
        assertEquals(Verdict.ECHO, echo.onCallback(1_170))
        assertEquals(Verdict.USER, echo.onCallback(1_200))
    }

    @Test
    fun overlappingRequestsEachExcuseTheirEcho() {
        echo.onRequest(1_000)
        echo.onRequest(1_050)
        assertEquals(Verdict.ECHO, echo.onCallback(1_100))
        assertEquals(Verdict.ECHO, echo.onCallback(1_150))
        assertEquals(Verdict.USER, echo.onCallback(1_160))
    }

    @Test
    fun aSlowEchoCountsUntilTheWindowEnds() {
        echo.onRequest(1_000)
        assertEquals(Verdict.ECHO, echo.onCallback(1_599))
        echo.onRequest(2_000)
        assertEquals(Verdict.USER, echo.onCallback(2_600))
    }

    @Test
    fun theWindowEndsBeforeTheNextRetry() {
        (1 until RingSilenceRetries.MAX_ATTEMPTS).forEach { attempt ->
            assertTrue(RingSilenceEcho.ECHO_WINDOW_MS < RingSilenceRetries.delayAfter(attempt)!!)
        }
    }

    @Test
    fun aRefusedRequestExcusesNothing() {
        echo.onRequest(1_000)
        echo.onRequestRefused()
        assertEquals(Verdict.USER, echo.onCallback(1_010))
    }

    @Test
    fun withoutARequestOrWithABogusClockSilenceWins() {
        assertEquals(Verdict.USER, echo.onCallback(1_000))
        echo.onRequest(1_000)
        assertEquals(Verdict.USER, echo.onCallback(900))
    }
}
