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
        )
    )

    @Test
    fun matrix() {
        for (case in matrix) {
            val actual = reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback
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
