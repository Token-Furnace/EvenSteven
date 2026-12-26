package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1344: an Android actual-routes observation older than the newest
 * confirmation or request must never win, whatever its age (1, 3, 9, 11 s).
 * Rule B's 2 s confirm-grace cap let the old observation win again from
 * 2 s until the settle-window expiry — the button kept the old output and
 * the next tap started from the wrong route.
 */
class RouteDisplayStaleActual1344Test {

    private fun displayAt(
        ageMs: Long,
        confirmedAtMs: Long = 100_000L,
        actualAtMs: Long = 50_000L,
        confirmedPlayback: AudioRoute = AudioRoute.EARPIECE,
        actualPlayback: AudioRoute = AudioRoute.SPEAKER,
        requested: AudioRoute = AudioRoute.SPEAKER
    ) = reportedRouteDisplay(
        requested = requested,
        confirmedPlayback = confirmedPlayback,
        confirmedCapture = null,
        legacyFallback = AudioRoute.EARPIECE,
        actualPlayback = actualPlayback,
        actualCapture = null,
        actualAgeMs = ageMs,
        confirmedAtMs = confirmedAtMs,
        actualAtMs = actualAtMs
    )

    @Test
    fun stalePreSwitchActualNeverWinsAtAnyAge() {
        for (ageMs in listOf(1_000L, 3_000L, 9_000L, 11_000L)) {
            val display = displayAt(ageMs)
            assertEquals(
                "age=$ageMs: pre-switch stale actual must not win",
                AudioRoute.EARPIECE, display.primary
            )
        }
    }

    @Test
    fun stalePreRequestActualNeverWinsAtAnyAge() {
        // Q1 request-stamp extension: same invariant for the unavailable case.
        for (ageMs in listOf(1_000L, 3_000L, 9_000L, 11_000L)) {
            val display = reportedRouteDisplay(
                requested = AudioRoute.BLUETOOTH,
                confirmedPlayback = null,
                confirmedCapture = null,
                legacyFallback = AudioRoute.EARPIECE,
                actualPlayback = AudioRoute.EARPIECE,
                actualCapture = null,
                actualAgeMs = ageMs,
                requestedAtMs = 100_000L,
                actualAtMs = 50_000L,
                engineReportUnavailable = true
            )
            assertEquals(
                "age=$ageMs: pre-request stale actual must not win",
                AudioRoute.BLUETOOTH, display.primary
            )
            if (ageMs <= 10_000L) {
                assertTrue("age=$ageMs: request shown pending inside settle", display.pending)
            }
        }
    }
}
