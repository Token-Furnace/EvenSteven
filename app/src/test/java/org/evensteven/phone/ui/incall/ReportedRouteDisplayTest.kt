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

    // ------------------------------------------------- actual expiry (#56 slice 6)

    @Test
    fun `actualOverrideExpired pins null negative boundary and window`() {
        val window = ACTUAL_ROUTE_SETTLE_WINDOW_MS
        assertFalse("unstamped never expires", actualOverrideExpired(null))
        assertFalse("negative skew treated fresh", actualOverrideExpired(-1L))
        assertFalse("far negative treated fresh", actualOverrideExpired(Long.MIN_VALUE))
        assertFalse("zero age fresh", actualOverrideExpired(0L))
        assertFalse("below window fresh", actualOverrideExpired(window - 1L))
        assertFalse("boundary age==window NOT expired", actualOverrideExpired(window))
        assertTrue("one past the window expired", actualOverrideExpired(window + 1L))
        assertTrue("huge age expired", actualOverrideExpired(Long.MAX_VALUE))
        assertFalse("custom window boundary not expired", actualOverrideExpired(5000L, windowMs = 5000L))
        assertTrue("custom window one past expired", actualOverrideExpired(5001L, windowMs = 5000L))
        assertFalse("null age never expires even zero window", actualOverrideExpired(null, windowMs = 0L))
    }

    private data class ExpiryCase(
        val name: String,
        val requested: AudioRoute?,
        val confirmedPlayback: AudioRoute?,
        val confirmedCapture: AudioRoute?,
        val legacyFallback: AudioRoute,
        val actualPlayback: AudioRoute?,
        val actualCapture: AudioRoute?,
        val actualAgeMs: Long?,
        val expectedPrimary: AudioRoute,
        val expectedCapture: AudioRoute?,
        val expectedMismatch: Boolean,
        val expectedPending: Boolean
    )

    private val expiryMatrix = listOf(
        // Fresh actual (below the window) still wins over the engine sides.
        ExpiryCase(
            name = "fresh actual wins below window",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS - 1L,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = true
        ),
        // Both actual sides expired: ignored, engine/request chain in charge.
        ExpiryCase(
            name = "expired both actuals ignored falls back to confirmed",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = AudioRoute.WIRED_HEADSET,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = true
        ),
        ExpiryCase(
            name = "expired playback-only actual ignored falls back to confirmed request",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = null,
            expectedMismatch = false,
            expectedPending = false
        ),
        // Boundary: age exactly the window is fresh, one past expires.
        ExpiryCase(
            name = "boundary age equals window not expired",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = AudioRoute.WIRED_HEADSET,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = AudioRoute.WIRED_HEADSET,
            expectedMismatch = true,
            expectedPending = true
        ),
        ExpiryCase(
            name = "boundary age window plus one expired",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = AudioRoute.WIRED_HEADSET,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = true
        ),
        // Null age: legacy unstamped observation never expires (back-compat).
        ExpiryCase(
            name = "null age never expires stale actual",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            actualAgeMs = null,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = true
        ),
        // Negative age (clock skew): treated fresh, stale actual keeps winning.
        ExpiryCase(
            name = "negative age treated fresh",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            actualAgeMs = -1L,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = true
        ),
        // Capture-only observation: one shared age expires it like any side.
        ExpiryCase(
            name = "fresh capture-only actual surfaces capture",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.WIRED_HEADSET,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS - 1L,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = AudioRoute.WIRED_HEADSET,
            expectedMismatch = true,
            expectedPending = false
        ),
        ExpiryCase(
            name = "expired capture-only actual falls back to confirmed capture",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.WIRED_HEADSET,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = AudioRoute.EARPIECE,
            expectedMismatch = true,
            expectedPending = false
        ),
        // Slice-2 interplay: expired actual no longer satisfies the pending
        // predicate's actual check; the in-flight request against stale
        // engine-confirmed values stays pending.
        ExpiryCase(
            name = "expired actual with unconfirmed request stays pending",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.SPEAKER,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = true
        ),
        // Mismatch after expiry is computed on the effective sides: an expired
        // actual differing from the request does NOT mark mismatch.
        ExpiryCase(
            name = "expired actual differing from request does not mark mismatch",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = null,
            expectedMismatch = false,
            expectedPending = false
        ),
        ExpiryCase(
            name = "expired capture differing from request does not mark mismatch",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = AudioRoute.EARPIECE,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            expectedPrimary = AudioRoute.BLUETOOTH,
            expectedCapture = null,
            expectedMismatch = false,
            expectedPending = false
        ),
        // Fresh actual still marks mismatch as before slice 6.
        ExpiryCase(
            name = "fresh actual differing from request marks mismatch",
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = 0L,
            expectedPrimary = AudioRoute.EARPIECE,
            expectedCapture = null,
            expectedMismatch = true,
            expectedPending = false
        )
    )

    @Test
    fun expiryMatrix() {
        for (case in expiryMatrix) {
            val actual = reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                actualAgeMs = case.actualAgeMs
            )
            assertEquals(case.name, case.expectedPrimary, actual.primary)
            assertEquals(case.name, case.expectedCapture, actual.capture)
            assertEquals(case.name, case.expectedMismatch, actual.mismatch)
            assertEquals(case.name, case.expectedPending, actual.pending)
        }
    }

    @Test
    fun `default actualAgeMs leaves every existing case byte-identical`() {
        val withDefault = { case: Case ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture
            )
        }
        val withNullAge = { case: Case ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                actualAgeMs = null
            )
        }
        for (case in matrix) {
            assertEquals(case.name, withDefault(case), withNullAge(case))
        }
        val pendingWithDefault = { case: PendingCase ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture
            ).pending
        }
        val pendingWithNullAge = { case: PendingCase ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                actualAgeMs = null
            ).pending
        }
        for (case in pendingMatrix) {
            assertEquals(case.name, pendingWithDefault(case), pendingWithNullAge(case))
        }
    }

    // ------------------------------------------------- #831 D2 route-label precedence

    @Test
    fun `unavailable report with stale bluetooth actual shows request pending not bluetooth`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = null,
            actualAgeMs = 0L,
            engineReportUnavailable = true
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertNull(display.capture)
        assertFalse(display.mismatch)
        assertTrue(display.pending)
    }

    @Test
    fun `unavailable with actual on another route marks switch failed both directions`() {
        // #831 acceptance 1.2: the user must see the switch did not take
        // (Android demonstrably still on a different route than wanted).
        val toEarpiece = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = AudioRoute.BLUETOOTH,
            actualAgeMs = 0L,
            engineReportUnavailable = true
        )
        assertTrue(toEarpiece.switchFailed)
        assertTrue(toEarpiece.pending)

        val toBluetooth = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            actualAgeMs = 0L,
            engineReportUnavailable = true
        )
        assertTrue(toBluetooth.switchFailed)
    }

    @Test
    fun `switch failed stays false when actual matches or nothing is unavailable`() {
        val settled = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = AudioRoute.BLUETOOTH,
            actualAgeMs = 0L,
            engineReportUnavailable = true
        )
        assertFalse(settled.switchFailed)

        val noActual = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = null,
            actualCapture = null,
            actualAgeMs = 0L,
            engineReportUnavailable = true
        )
        assertFalse(noActual.switchFailed)

        val confirmedMismatch = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = AudioRoute.BLUETOOTH,
            actualAgeMs = 0L
        )
        assertFalse(confirmedMismatch.switchFailed)
    }

    @Test
    fun `switch failed suppressed inside confirm grace, fires after it`() {
        // #831-followup (Codex review): during the normal pending
        // interval (fresh Bluetooth request, actual still earpiece,
        // engine unavailable while SCO settles) the failure text must
        // not flag; once the request ages past the confirm grace on
        // the same stamps it must.
        val pending = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            actualAgeMs = 100L,
            requestedAtMs = 1_000L,
            actualAtMs = 1_100L,
            engineReportUnavailable = true
        )
        assertFalse(pending.switchFailed)
        assertTrue(pending.pending)

        val aged = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            actualAgeMs = 2_500L,
            requestedAtMs = 0L,
            actualAtMs = 1_000L,
            engineReportUnavailable = true
        )
        assertTrue(aged.switchFailed)
    }

    @Test
    fun `switch failed reads raw actual even when expired`() {
        // Raw (pre-expiry) actual counts for switchFailed even after the
        // settle window nulls the effective actual (Q2 pattern).
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = AudioRoute.BLUETOOTH,
            actualAgeMs = 60_000L,
            engineReportUnavailable = true
        )
        assertTrue(display.switchFailed)
    }

    @Test
    fun `fresh confirmed newer than pre-switch actual within grace wins`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            actualAgeMs = 500L,
            confirmedAtMs = 10_000L,
            actualAtMs = 9_000L
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertNull(display.capture)
        assertFalse(display.mismatch)
        assertFalse(display.pending)
    }

    @Test
    fun `genuine actual sample newer than confirmed still wins`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = AudioRoute.EARPIECE,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null,
            actualAgeMs = 500L,
            confirmedAtMs = 10_000L,
            actualAtMs = 11_000L
        )
        assertEquals(AudioRoute.SPEAKER, display.primary)
        assertNull(display.capture)
        assertTrue(display.mismatch)
        assertFalse(display.pending)
    }

    @Test
    fun `new precedence params absent keep every existing matrix byte-identical`() {
        val absent = { case: Case ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture
            )
        }
        val explicitDefaults = { case: Case ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                confirmedAtMs = null,
                requestedAtMs = null,
                engineReportUnavailable = false,
                actualAtMs = null
            )
        }
        for (case in matrix) {
            assertEquals(case.name, absent(case), explicitDefaults(case))
        }
        val pendingAbsent = { case: PendingCase ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture
            ).pending
        }
        val pendingExplicitDefaults = { case: PendingCase ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                confirmedAtMs = null,
                requestedAtMs = null,
                engineReportUnavailable = false,
                actualAtMs = null
            ).pending
        }
        for (case in pendingMatrix) {
            assertEquals(case.name, pendingAbsent(case), pendingExplicitDefaults(case))
        }
        val expiryAbsent = { case: ExpiryCase ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                actualAgeMs = case.actualAgeMs
            )
        }
        val expiryExplicitDefaults = { case: ExpiryCase ->
            reportedRouteDisplay(
                requested = case.requested,
                confirmedPlayback = case.confirmedPlayback,
                confirmedCapture = case.confirmedCapture,
                legacyFallback = case.legacyFallback,
                actualPlayback = case.actualPlayback,
                actualCapture = case.actualCapture,
                actualAgeMs = case.actualAgeMs,
                confirmedAtMs = null,
                requestedAtMs = null,
                engineReportUnavailable = false,
                actualAtMs = null
            )
        }
        for (case in expiryMatrix) {
            assertEquals(case.name, expiryAbsent(case), expiryExplicitDefaults(case))
        }
    }

    // ------------------------------------------- #831-followup Q1 + Q2

    @Test
    fun `q1 explicit bluetooth tap unavailable with pre-tap earpiece actual shows bluetooth pending`() {
        // S12: honest UNAVAILABLE (nothing confirmed, confirmedAtMs=null so
        // rule B cannot fire), explicit BLUETOOTH request stamped after the
        // fresh EARPIECE sample. Before the fix this rendered EARPIECE
        // ("Phone") as pending; the pre-switch sample must not win.
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = 500L,
            confirmedAtMs = null,
            requestedAtMs = 10_000L,
            engineReportUnavailable = true,
            actualAtMs = 9_000L
        )
        assertEquals(AudioRoute.BLUETOOTH, display.primary)
        assertNull(display.capture)
        assertFalse(display.mismatch)
        assertTrue(display.pending)
    }

    @Test
    fun `q1 derived unavailable without explicit flag behaves the same`() {
        // reportUnavailable also derives from both-confirmed-null + request.
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = 0L,
            confirmedAtMs = null,
            requestedAtMs = 10_000L,
            engineReportUnavailable = false,
            actualAtMs = 9_500L
        )
        assertEquals(AudioRoute.BLUETOOTH, display.primary)
        assertFalse(display.mismatch)
        assertTrue(display.pending)
    }

    @Test
    fun `q1 earpiece sample newer than the request still wins`() {
        // Genuine post-tap sample: actual-wins behaviour unchanged.
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = 500L,
            confirmedAtMs = null,
            requestedAtMs = 9_000L,
            engineReportUnavailable = true,
            actualAtMs = 10_000L
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertTrue(display.mismatch)
        assertTrue(display.pending)
    }

    @Test
    fun `q1 earpiece sample past the confirm grace never wins (#1344)`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_CONFIRM_GRACE_MS + 1L,
            confirmedAtMs = null,
            requestedAtMs = 10_000L,
            engineReportUnavailable = true,
            actualAtMs = 9_000L
        )
        // #1344: a pre-request sample older than the newest request never
        // wins, whatever its age — the request itself is shown pending.
        assertEquals(AudioRoute.BLUETOOTH, display.primary)
        assertTrue(display.pending)
    }

    @Test
    fun `q1 no request stamp keeps legacy actual-wins byte-identical`() {
        // Unstamped callers cannot prove the sample predates the tap.
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = 500L,
            confirmedAtMs = null,
            requestedAtMs = null,
            engineReportUnavailable = true,
            actualAtMs = 9_000L
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertTrue(display.mismatch)
        assertTrue(display.pending)
    }

    @Test
    fun `q2 expired stuck bluetooth actual still shows request pending not settled`() {
        // S13: req=EARPIECE, unavailable, actual=BLUETOOTH older than the
        // settle window. Before the fix, expiry nulled the actual before
        // rule-A detection, so the display was EARPIECE pending=false —
        // silently settled, unbounded. Both age directions must be pending.
        for (ageMs in listOf(0L, ACTUAL_ROUTE_SETTLE_WINDOW_MS, ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L, 60_000L)) {
            val display = reportedRouteDisplay(
                requested = AudioRoute.EARPIECE,
                confirmedPlayback = null,
                confirmedCapture = null,
                legacyFallback = AudioRoute.SPEAKER,
                actualPlayback = AudioRoute.BLUETOOTH,
                actualCapture = null,
                actualAgeMs = ageMs,
                engineReportUnavailable = true,
                actualAtMs = 9_000L
            )
            assertEquals("ageMs=$ageMs primary", AudioRoute.EARPIECE, display.primary)
            assertNull("ageMs=$ageMs capture", display.capture)
            assertFalse("ageMs=$ageMs mismatch", display.mismatch)
            assertTrue("ageMs=$ageMs pending", display.pending)
        }
    }

    @Test
    fun `q2 expired stuck bluetooth actual without explicit unavailable flag stays pending`() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.SPEAKER,
            actualPlayback = AudioRoute.BLUETOOTH,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            engineReportUnavailable = false,
            actualAtMs = 9_000L
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
        assertTrue(display.pending)
    }

    @Test
    fun `q2 expired non-bluetooth actual keeps existing expiry behaviour`() {
        // Direction guard: Q2 changes only the blocked-Bluetooth pending
        // signal. An expired EARPIECE actual against a Bluetooth request
        // still expires to the confirmed/request chain exactly as before.
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = null,
            actualAgeMs = ACTUAL_ROUTE_SETTLE_WINDOW_MS + 1L,
            confirmedAtMs = null,
            requestedAtMs = 10_000L,
            engineReportUnavailable = true,
            actualAtMs = 9_000L
        )
        assertEquals(AudioRoute.BLUETOOTH, display.primary)
        assertFalse(display.mismatch)
        assertFalse(display.pending)
    }

    // ------------------------------------------------------- #1165 earpiece-less

    @Test
    fun `earpiece-less device actual earpiece sample never wins over confirmed speaker`() {
        // #1165: comm device reads earpiece (framework default) while
        // the SDK stream plays on the loudspeaker; with EARPIECE not
        // offered the actual sample must be suppressed.
        val display = reportedRouteDisplay(
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = AudioRoute.SPEAKER,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            actualAgeMs = 0L,
            offeredRoutes = setOf(AudioRoute.SPEAKER)
        )
        assertEquals(AudioRoute.SPEAKER, display.primary)
        assertFalse(display.mismatch)
    }

    @Test
    fun `earpiece-less device requested earpiece never shows as primary`() {
        // #1165: null-null branch — a stuck EARPIECE request (Telecom
        // echo recorded before the coordinator guard) must display the
        // offered SPEAKER route, never "Phone".
        val display = reportedRouteDisplay(
            requested = AudioRoute.EARPIECE,
            confirmedPlayback = null,
            confirmedCapture = null,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null,
            offeredRoutes = setOf(AudioRoute.SPEAKER)
        )
        assertEquals(AudioRoute.SPEAKER, display.primary)
    }

    @Test
    fun `earpiece offered device display unchanged by guard`() {
        // Phones with an earpiece: offered set contains EARPIECE, the
        // guard is inert and the legacy actual-wins behaviour stands.
        val display = reportedRouteDisplay(
            requested = AudioRoute.SPEAKER,
            confirmedPlayback = AudioRoute.SPEAKER,
            confirmedCapture = AudioRoute.SPEAKER,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.EARPIECE,
            actualCapture = AudioRoute.EARPIECE,
            actualAgeMs = 0L,
            offeredRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )
        assertEquals(AudioRoute.EARPIECE, display.primary)
    }
}
