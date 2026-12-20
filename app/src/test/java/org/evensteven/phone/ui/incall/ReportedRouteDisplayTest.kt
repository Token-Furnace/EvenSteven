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

    // ---------------------------------------------------------------- pending

    private data class PendingCase(
        val name: String,
        val requested: AudioRoute?,
        val confirmedPlayback: AudioRoute?,
        val confirmedCapture: AudioRoute?,
        val legacyFallback: AudioRoute,
        val actualPlayback: AudioRoute?,
        val actualCapture: AudioRoute?,
        val expectedPending: Boolean
    )

    private val pendingMatrix = listOf(
        // No request in flight: nothing can be pending, even when the shown
        // route differs from nothing at all (stale confirmation shown).
        PendingCase(
            name = "no request never pending with stale confirmed playback",
            requested = null,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null,
            expectedPending = false
        ),
        PendingCase(
            name = "no request never pending with stale actual playback",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            expectedPending = false
        ),
        // The request itself is observed applied: not pending.
        PendingCase(
            name = "actual equals requested is not pending",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = null,
            expectedPending = false
        ),
        // The engine confirmed the request: not pending even when a stale
        // actual observation overrides the display (actual wins for display).
        PendingCase(
            name = "confirmed equals requested not pending despite stale actual",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            expectedPending = false
        ),
        PendingCase(
            name = "confirmed equals requested not pending with null actual",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null,
            expectedPending = false
        ),
        // Requested route not shown and nothing confirms or observes it.
        PendingCase(
            name = "stale confirmed only is pending",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null,
            expectedPending = true
        ),
        PendingCase(
            name = "stale actual only is pending",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            expectedPending = true
        ),
        PendingCase(
            name = "both stale sides differ from request is pending",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.WIRED_HEADSET,
            actualCapture = null,
            expectedPending = true
        ),
        // Capture-side differences alone never mark the playback tile pending.
        PendingCase(
            name = "capture differences alone not pending when playback matches request",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.WIRED_HEADSET,
            expectedPending = false
        ),
        PendingCase(
            name = "capture-only confirmation not pending when request is shown",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = null,
            actualCapture = null,
            expectedPending = false
        ),
        // Legacy fallback only, no request: nothing pending.
        PendingCase(
            name = "legacy fallback only not pending",
            requested = null,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.BLUETOOTH,
            actualPlayback = null,
            actualCapture = null,
            expectedPending = false
        ),
        // No confirmation at all: the request itself is shown, so nothing pending.
        PendingCase(
            name = "all-null confirmed with request not pending",
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null,
            expectedPending = false
        ),
        // Request applied and confirmed everywhere.
        PendingCase(
            name = "applied route everywhere not pending",
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            expectedPending = false
        )
    )

    @Test
    fun pendingMatrix() {
        for (case in pendingMatrix) {
            val actual = reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture
            )
            assertEquals(case.name, case.expectedPending, actual.pending)
        }
    }

    @Test
    fun `pending keeps primary capture and mismatch fields unchanged`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertNull(display.capture)
        assertTrue(display.mismatch)
        assertTrue(display.pending)
    }

    @Test
    fun `confirmed equals requested keeps mismatch true when stale actual overrides`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertTrue(display.mismatch)
        assertFalse(display.pending)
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
