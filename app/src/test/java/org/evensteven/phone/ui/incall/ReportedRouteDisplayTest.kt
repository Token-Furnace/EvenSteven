package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Matrix tests for [reportedRouteDisplay] (issue #56 slice B).
 *
 * No InCallLogic test harness exists in the packet scope, so this is a new
 * file in the in-call test package. Tests are written, not run here.
 */
class ReportedRouteDisplayTest {

    private data class Case(
        val name: String,
        val requested: AudioRoute?,
        val confirmedPlayback: AudioRoute?,
        val confirmedCapture: AudioRoute?,
        val legacyFallback: AudioRoute,
        val actualPlayback: AudioRoute? = null,
        val actualCapture: AudioRoute? = null,
        val expectedPrimary: AudioRoute,
        val expectedCapture: AudioRoute?,
        val expectedMismatch: Boolean
    )

    private val matrix = listOf(
        // BT requested, speaker confirmed: playback confirmation wins.
        Case(
            name = "bluetooth requested, speaker confirmed",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true
        ),
        // Only the microphone differs from the request.
        Case(
            name = "capture-only difference",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = AudioRoute.EARPIECE,
            expectedMismatch = true
        ),
        // Headset output paired with the handset microphone.
        Case(
            name = "headset output with handset microphone",
            requested = AudioRoute.WIRED_HEADSET,
            confirmedPlayback = AudioRoute.WIRED_HEADSET,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.WIRED_HEADSET,
            expectedCapture = AudioRoute.EARPIECE,
            expectedMismatch = true
        ),
        // Everything confirmed as requested: no mismatch, no capture badge.
        Case(
            name = "confirmed equals requested",
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = false
        ),
        // No confirmation at all: show the request.
        Case(
            name = "all-null confirmed with request",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = false
        ),
        // No request and no confirmation: legacy audioRoute fallback.
        Case(
            name = "all-null confirmed and requested falls back to legacy",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.BLUETOOTH,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = null,
            expectedMismatch = false
        ),
        // Legacy-only fallback when nothing else is known.
        Case(
            name = "legacy-only fallback",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = false
        ),
        // Confirmed with no request: cannot match, so mismatch.
        Case(
            name = "confirmed playback without request is a mismatch",
            requested = null,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true
        ),
        // Capture-only with no request: primary falls back, capture surfaces.
        Case(
            name = "capture-only without request falls back for primary",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = AudioRoute.BLUETOOTH,
            expectedMismatch = true
        ),
        // Capture equal to the confirmed playback is not surfaced separately.
        Case(
            name = "capture equal to confirmed playback is not surfaced",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = AudioRoute.SPEAKER,
            legacyFallback = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = false
        ),
        // ------------------------------------------------ actual-side matrix (#56 slice 1)
        // (a) actual playback only (capture null): primary is the actual playback.
        Case(
            name = "actual playback only overrides engine playback",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = null,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = null,
            expectedMismatch = true
        ),
        Case(
            name = "actual playback only without request shows actual",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true
        ),
        Case(
            name = "actual playback only keeps engine capture side",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.WIRED_HEADSET,
            actualCapture = null,
            expectedPrimary = AudioRoute.WIRED_HEADSET,
            expectedCapture = AudioRoute.BLUETOOTH,
            expectedMismatch = true
        ),
        // (b) actual capture only (playback null): primary falls back to
        // requested/confirmed/legacy, capture is the actual capture.
        Case(
            name = "actual capture only falls back to requested primary",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.WIRED_HEADSET,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = AudioRoute.WIRED_HEADSET,
            expectedMismatch = true
        ),
        Case(
            name = "actual capture only keeps confirmed playback primary",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.BLUETOOTH,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = AudioRoute.BLUETOOTH,
            expectedMismatch = true
        ),
        Case(
            name = "actual capture only without request falls back to legacy primary",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = null,
            actualCapture = AudioRoute.BLUETOOTH,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = AudioRoute.BLUETOOTH,
            expectedMismatch = true
        ),
        // (c) both actual sides present: primary is the actual playback, capture actual.
        Case(
            name = "both actual sides override engine values",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = AudioRoute.WIRED_HEADSET,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = AudioRoute.WIRED_HEADSET,
            expectedMismatch = true
        ),
        Case(
            name = "both actual sides equal hides capture equal to primary",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = true
        ),
        // (d) actual equals the request: no mismatch.
        Case(
            name = "actual equals requested on both sides is no mismatch",
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = false
        ),
        Case(
            name = "actual playback equals requested with equal engine capture is no mismatch",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = null,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = null,
            expectedMismatch = false
        ),
        Case(
            name = "actual equals confirmed but differs from request is mismatch",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = true
        ),
        // (e) actual differs from the request: mismatch true.
        Case(
            name = "actual playback differs from request is mismatch",
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true
        ),
        Case(
            name = "actual capture differs from request is mismatch",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = AudioRoute.EARPIECE,
            expectedMismatch = true
        ),
        // (f) capture equal to the primary playback: pinned per current logic
        // (takeIf hides it; mismatch still computed on the raw capture side).
        Case(
            name = "capture equal to primary playback equal to request is hidden without mismatch",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.SPEAKER,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = false
        ),
        Case(
            name = "capture equal to primary playback differing from request is hidden with mismatch",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = true
        ),
        Case(
            name = "capture equal to legacy primary playback is hidden with null-request mismatch",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = null,
            actualCapture = AudioRoute.SPEAKER,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true
        )
    )

    @Test
    fun matrix() {
        for (case in matrix) {
            val actual = reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture
            )
            assertEquals(case.name, case.expectedPrimary, actual.primary)
            assertEquals(case.name, case.expectedCapture, actual.capture)
            assertEquals(case.name, case.expectedMismatch, actual.mismatch)
        }
    }

    @Test
    fun `bluetooth requested with speaker confirmed shows speaker and mismatch`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE
        )
        assertEquals(AudioRoute.SPEAKER, display.primary)
        assertNull(display.capture)
        assertTrue(display.mismatch)
    }

    @Test
    fun `capture-only difference surfaces capture and mismatch`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER
        )
        assertEquals(AudioRoute.BLUETOOTH, display.primary)
        assertEquals(AudioRoute.EARPIECE, display.capture)
        assertTrue(display.mismatch)
    }

    @Test
    fun `confirmed equal to requested is not a mismatch`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertNull(display.capture)
        assertFalse(display.mismatch)
    }

    @Test
    fun `no confirmed values uses request then legacy fallback`() {
        assertEquals(
            AudioRoute.SPEAKER,
            reportedRouteDisplay(
                requested = AudioRoute.SPEAKER,
                confirmedPlayback = null,
                confirmedCapture = null,
                legacyFallback = AudioRoute.EARPIECE
            ).primary
        )
        assertEquals(
            AudioRoute.BLUETOOTH,
            reportedRouteDisplay(
                requested = null,
                confirmedPlayback = null,
                confirmedCapture = null,
                legacyFallback = AudioRoute.BLUETOOTH
            ).primary
        )
    }
}
