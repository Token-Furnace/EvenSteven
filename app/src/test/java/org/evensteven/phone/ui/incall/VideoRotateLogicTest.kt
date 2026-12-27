package org.evensteven.phone.ui.incall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host tests for the pure rotation-offer machine (VideoRotateLogic) and the
 * degree mapping it consumes. Every transition is driven by hand-passed
 * monotonic times; the Android glue only forwards sensor degrees and ticks.
 */
class VideoRotateLogicTest {

    private val portrait = RotateOfferState(shown = VideoShownOrientation.PORTRAIT)

    /** Drives [state] through a candidate held past the debounce. */
    private fun confirm(
        state: RotateOfferState,
        physical: VideoShownOrientation,
        atMs: Long,
    ): RotateOfferState {
        val candidate = VideoRotateLogic.onCandidate(state, physical, atMs)
        return VideoRotateLogic.tick(candidate, atMs + VideoRotateLogic.DEBOUNCE_MS, accessibilityAid = false)
    }

    // -- degree mapping ----------------------------------------------------

    @Test
    fun degreeMapping_portraitNaturalHandsArePinned() {
        // The sign the whole feature hangs on: 90 degrees clockwise from
        // upright on a portrait-natural phone wants REVERSE_LANDSCAPE.
        assertEquals(VideoShownOrientation.PORTRAIT, VideoRotateLogic.orientationForDegree(0, false))
        assertEquals(
            VideoShownOrientation.REVERSE_LANDSCAPE,
            VideoRotateLogic.orientationForDegree(90, false),
        )
        assertEquals(
            VideoShownOrientation.REVERSE_PORTRAIT,
            VideoRotateLogic.orientationForDegree(180, false),
        )
        assertEquals(VideoShownOrientation.LANDSCAPE, VideoRotateLogic.orientationForDegree(270, false))
        // Quadrant edges and wrap-around.
        assertEquals(VideoShownOrientation.PORTRAIT, VideoRotateLogic.orientationForDegree(44, false))
        assertEquals(
            VideoShownOrientation.REVERSE_LANDSCAPE,
            VideoRotateLogic.orientationForDegree(46, false),
        )
        assertEquals(VideoShownOrientation.PORTRAIT, VideoRotateLogic.orientationForDegree(359, false))
        assertEquals(VideoShownOrientation.PORTRAIT, VideoRotateLogic.orientationForDegree(360, false))
        assertNull(VideoRotateLogic.orientationForDegree(-1, false))
    }

    @Test
    fun degreeMapping_landscapeNaturalIsTheSameCycleShifted() {
        assertEquals(VideoShownOrientation.LANDSCAPE, VideoRotateLogic.orientationForDegree(0, true))
        assertEquals(VideoShownOrientation.PORTRAIT, VideoRotateLogic.orientationForDegree(90, true))
        assertEquals(
            VideoShownOrientation.REVERSE_LANDSCAPE,
            VideoRotateLogic.orientationForDegree(180, true),
        )
        assertEquals(
            VideoShownOrientation.REVERSE_PORTRAIT,
            VideoRotateLogic.orientationForDegree(270, true),
        )
        assertNull(VideoRotateLogic.orientationForDegree(-1, true))
    }

    @Test
    fun degreeMapping_agreesWithDisplayRotationCompensation() {
        // The display compensates by the negated sensor angle; the shown
        // orientation derived from that display rotation must be the
        // orientation the sensor degree asks for, at every centre, on both
        // natural orientations.
        for (naturalLandscape in listOf(false, true)) {
            for (orientation in VideoShownOrientation.entries) {
                val degrees = VideoRotateLogic.centreDegree(orientation, naturalLandscape)
                assertEquals(
                    "sensor $degrees naturalLandscape=$naturalLandscape",
                    orientation,
                    VideoRotateLogic.orientationForDegree(degrees, naturalLandscape),
                )
                assertEquals(
                    "display ${360 - degrees} naturalLandscape=$naturalLandscape",
                    orientation,
                    VideoRotateLogic.shownForDisplayRotation((360 - degrees) % 360, naturalLandscape),
                )
            }
        }
    }

    @Test
    fun shownForDisplayRotation_keepsOneCycleOrderForBothNaturalOrientations() {
        // Increasing the display rotation by 90 degrees always advances one
        // step in the same cyclic order, whatever the natural orientation.
        // This is what makes the natural-landscape table a shift of the
        // portrait one (the AOSP DisplayRotation portrait/landscape tables
        // cannot reverse the cycle): swapping only the natural-landscape
        // 90/270 entries would reverse it and contradict the portrait table.
        val next = mapOf(
            VideoShownOrientation.PORTRAIT to VideoShownOrientation.LANDSCAPE,
            VideoShownOrientation.LANDSCAPE to VideoShownOrientation.REVERSE_PORTRAIT,
            VideoShownOrientation.REVERSE_PORTRAIT to VideoShownOrientation.REVERSE_LANDSCAPE,
            VideoShownOrientation.REVERSE_LANDSCAPE to VideoShownOrientation.PORTRAIT,
        )
        for (naturalLandscape in listOf(false, true)) {
            for (rotation in listOf(0, 90, 180, 270)) {
                assertEquals(
                    "rotation $rotation naturalLandscape=$naturalLandscape",
                    next.getValue(VideoRotateLogic.shownForDisplayRotation(rotation, naturalLandscape)),
                    VideoRotateLogic.shownForDisplayRotation((rotation + 90) % 360, naturalLandscape),
                )
            }
        }
    }

    @Test
    fun naturalLandscape_fromConfigurationAxisAndDisplayRotation() {
        // Natural axis shows in the configuration at rotation 0/180 and is
        // swapped in it at 90/270.
        assertTrue(VideoRotateLogic.naturalLandscape(configurationLandscape = true, displayRotationDegrees = 0))
        assertTrue(VideoRotateLogic.naturalLandscape(configurationLandscape = true, displayRotationDegrees = 180))
        assertTrue(VideoRotateLogic.naturalLandscape(configurationLandscape = false, displayRotationDegrees = 90))
        assertTrue(VideoRotateLogic.naturalLandscape(configurationLandscape = false, displayRotationDegrees = 270))
        assertEquals(
            false,
            VideoRotateLogic.naturalLandscape(configurationLandscape = false, displayRotationDegrees = 0),
        )
        assertEquals(
            false,
            VideoRotateLogic.naturalLandscape(configurationLandscape = true, displayRotationDegrees = 90),
        )
    }

    @Test
    fun hysteresis_switchesOnlyNearTheNewQuadrantCentre() {
        val previous = VideoShownOrientation.PORTRAIT
        // 80 degrees is 10 from the reverse-landscape centre (90): switch.
        assertEquals(
            VideoShownOrientation.REVERSE_LANDSCAPE,
            VideoRotateLogic.orientationForDegree(80, false, previous),
        )
        // 50 degrees is 40 from that centre (dead zone): keep the previous.
        assertEquals(
            previous,
            VideoRotateLogic.orientationForDegree(50, false, previous),
        )
        // Flat/unknown never switches.
        assertEquals(previous, VideoRotateLogic.orientationForDegree(-1, false, previous))
        // With no previous quadrant the naive quadrant is accepted as-is.
        assertEquals(
            VideoShownOrientation.REVERSE_LANDSCAPE,
            VideoRotateLogic.orientationForDegree(50, false, null),
        )
        assertNull(VideoRotateLogic.orientationForDegree(-1, false, null))
    }

    // -- machine: button and popup lifetime --------------------------------

    @Test
    fun mismatchShowsTheButtonAfterDebounceOnly() {
        val candidate = VideoRotateLogic.onCandidate(
            portrait,
            VideoShownOrientation.REVERSE_LANDSCAPE,
            nowMs = 1_000L,
        )
        val early = VideoRotateLogic.tick(candidate, 1_499L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.NONE, early.phase)
        assertNull(early.physical)

        val confirmed = VideoRotateLogic.tick(candidate, 1_500L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.BUTTON, confirmed.phase)
        assertEquals(VideoShownOrientation.REVERSE_LANDSCAPE, confirmed.physical)
        assertEquals(1_500L, confirmed.buttonSinceMs)
    }

    @Test
    fun candidateRestartingDuringDebounceDelaysConfirmation() {
        val first = VideoRotateLogic.onCandidate(
            portrait,
            VideoShownOrientation.REVERSE_LANDSCAPE,
            nowMs = 0L,
        )
        val restarted = VideoRotateLogic.onCandidate(first, VideoShownOrientation.LANDSCAPE, nowMs = 400L)
        val stillEarly = VideoRotateLogic.tick(restarted, 899L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.NONE, stillEarly.phase)
        val confirmed = VideoRotateLogic.tick(restarted, 900L, accessibilityAid = false)
        assertEquals(VideoShownOrientation.LANDSCAPE, confirmed.physical)
        assertEquals(RotateOfferPhase.BUTTON, confirmed.phase)
    }

    @Test
    fun untouchedButtonBecomesPopupAfterFiveSeconds() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val before = VideoRotateLogic.tick(button, button.buttonSinceMs + 4_999L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.BUTTON, before.phase)

        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.POPUP, popup.phase)
        assertEquals(button.buttonSinceMs + 5_000L, popup.popupSinceMs)
    }

    @Test
    fun popupTimesOutAfterFiveSecondsAndSuppresses() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)

        val before = VideoRotateLogic.tick(popup, popup.popupSinceMs + 4_999L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.POPUP, before.phase)

        val dismissed = VideoRotateLogic.tick(popup, popup.popupSinceMs + 5_000L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.NONE, dismissed.phase)
        assertEquals(VideoShownOrientation.REVERSE_LANDSCAPE, dismissed.suppressed)
    }

    @Test
    fun suppressionHoldsUntilPhysicalOrientationChanges() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)
        val dismissed = VideoRotateLogic.tick(popup, popup.popupSinceMs + 5_000L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.NONE, dismissed.phase)

        // Still held the same way: ticks and fresh candidates offer nothing.
        val later = VideoRotateLogic.tick(dismissed, dismissed.popupSinceMs + 60_000L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.NONE, later.phase)

        // Back to the shown orientation clears the suppression...
        val back = confirm(later, VideoShownOrientation.PORTRAIT, atMs = 100_000L)
        assertEquals(RotateOfferPhase.NONE, back.phase)
        assertNull(back.suppressed)

        // ...so turning the same way again offers afresh.
        val again = confirm(back, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 110_000L)
        assertEquals(RotateOfferPhase.BUTTON, again.phase)
    }

    @Test
    fun noDismissesAndSuppressesTheSameWay() {
        val button = confirm(portrait, VideoShownOrientation.LANDSCAPE, atMs = 0L)
        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)

        val refused = VideoRotateLogic.onNo(popup)
        assertEquals(RotateOfferPhase.NONE, refused.phase)
        assertEquals(VideoShownOrientation.LANDSCAPE, refused.suppressed)

        // A different differing quadrant is a change: offered again.
        val changed = confirm(refused, VideoShownOrientation.REVERSE_PORTRAIT, atMs = 50_000L)
        assertEquals(RotateOfferPhase.BUTTON, changed.phase)
        assertEquals(VideoShownOrientation.REVERSE_PORTRAIT, changed.physical)
    }

    @Test
    fun turningBackEndsButtonAndPopup() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val backFromButton = confirm(button, VideoShownOrientation.PORTRAIT, atMs = 2_000L)
        assertEquals(RotateOfferPhase.NONE, backFromButton.phase)
        assertEquals(VideoShownOrientation.PORTRAIT, backFromButton.physical)

        val popupButton = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val popup = VideoRotateLogic.tick(popupButton, popupButton.buttonSinceMs + 5_000L, accessibilityAid = false)
        val backFromPopup = confirm(popup, VideoShownOrientation.PORTRAIT, atMs = 20_000L)
        assertEquals(RotateOfferPhase.NONE, backFromPopup.phase)
    }

    @Test
    fun newQuadrantWhileButtonIsUpRestartsItsClock() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val changed = confirm(button, VideoShownOrientation.LANDSCAPE, atMs = 4_000L)
        assertEquals(RotateOfferPhase.BUTTON, changed.phase)
        assertEquals(4_500L, changed.buttonSinceMs)
        // The original deadline must not fire the popup early.
        val stillButton = VideoRotateLogic.tick(changed, button.buttonSinceMs + 5_000L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.BUTTON, stillButton.phase)
    }

    // -- machine: accessibility ---------------------------------------------

    @Test
    fun accessibilityAidStopsAllTimeouts() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val held = VideoRotateLogic.tick(button, button.buttonSinceMs + 120_000L, accessibilityAid = true)
        assertEquals(RotateOfferPhase.BUTTON, held.phase)

        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)
        val heldPopup = VideoRotateLogic.tick(popup, popup.popupSinceMs + 120_000L, accessibilityAid = true)
        assertEquals(RotateOfferPhase.POPUP, heldPopup.phase)
    }

    @Test
    fun accessibilityTimeDoesNotCountTowardsATimeout() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        // Aid on far past the deadline: clock is refreshed, still a button.
        val held = VideoRotateLogic.tick(button, button.buttonSinceMs + 60_000L, accessibilityAid = true)
        assertEquals(RotateOfferPhase.BUTTON, held.phase)
        assertEquals(button.buttonSinceMs + 60_000L, held.buttonSinceMs)

        // Aid off again: a fresh five seconds runs from the refreshed clock.
        val resumedEarly = VideoRotateLogic.tick(held, held.buttonSinceMs + 4_999L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.BUTTON, resumedEarly.phase)
        val resumedPopup = VideoRotateLogic.tick(held, held.buttonSinceMs + 5_000L, accessibilityAid = false)
        assertEquals(RotateOfferPhase.POPUP, resumedPopup.phase)
    }

    // -- machine: accepting --------------------------------------------------

    @Test
    fun buttonTapAndYesEndTheOffer() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        assertEquals(RotateOfferPhase.NONE, VideoRotateLogic.onButtonTap(button).phase)

        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)
        val accepted = VideoRotateLogic.onYes(popup)
        assertEquals(RotateOfferPhase.NONE, accepted.phase)
        assertNull(accepted.suppressed)
    }

    @Test
    fun shownChangedToPhysicalEndsTheOfferAndClearsSuppression() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val popup = VideoRotateLogic.tick(button, button.buttonSinceMs + 5_000L, accessibilityAid = false)
        val refused = VideoRotateLogic.onNo(popup)
        assertEquals(VideoShownOrientation.REVERSE_LANDSCAPE, refused.suppressed)

        val rotated = VideoRotateLogic.onShownChanged(
            refused,
            VideoShownOrientation.REVERSE_LANDSCAPE,
            nowMs = 30_000L,
        )
        assertEquals(VideoShownOrientation.REVERSE_LANDSCAPE, rotated.shown)
        assertEquals(RotateOfferPhase.NONE, rotated.phase)
        assertNull(rotated.suppressed)
    }

    @Test
    fun shownChangedAwayFromKnownPhysicalStartsTheButton() {
        // Physical is already confirmed (e.g. seen before the lock synced):
        // learning a different shown orientation starts the offer at once.
        val known = confirm(portrait, VideoShownOrientation.PORTRAIT, atMs = 0L)
        assertEquals(RotateOfferPhase.NONE, known.phase)
        val moved = VideoRotateLogic.onShownChanged(known, VideoShownOrientation.LANDSCAPE, nowMs = 5_000L)
        assertEquals(RotateOfferPhase.BUTTON, moved.phase)
        assertEquals(5_000L, moved.buttonSinceMs)
    }

    @Test
    fun nullCandidateNeverDisturbsTheMachine() {
        val button = confirm(portrait, VideoShownOrientation.REVERSE_LANDSCAPE, atMs = 0L)
        val afterFlat = VideoRotateLogic.onCandidate(button, null, nowMs = 10_000L)
        assertEquals(button, afterFlat)
    }

    // -- control fade timings (video only; constants shared with the UI) ----

    @Test
    fun controlFadeTimingsMatchTheOwnerSpec() {
        assertEquals(4_000L, CONTROLS_AUTO_HIDE_MS)
        assertEquals(1_000L, CONTROLS_FADE_OUT_MS.toLong())
        assertEquals(150L, CONTROLS_FADE_IN_MS.toLong())
    }
}
