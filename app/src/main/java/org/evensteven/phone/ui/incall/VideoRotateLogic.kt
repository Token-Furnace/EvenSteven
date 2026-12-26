package org.evensteven.phone.ui.incall

/**
 * Pure decisions for the video-call rotation offer (no Android types, no
 * Compose): the sensor degree mapping with hysteresis, and the offer state
 * machine. Time is passed in ([nowMs] monotonic stamps), so the glue in
 * VideoRotateOffer.kt only feeds sensor degrees and ticks, and host tests
 * drive every transition by hand.
 *
 * Sign convention (pinned by unit tests): on a portrait-natural phone the
 * device turned 90 degrees clockwise from upright wants
 * [VideoShownOrientation.REVERSE_LANDSCAPE]; 270 degrees clockwise (90
 * counter-clockwise) wants [VideoShownOrientation.LANDSCAPE]. The sensor
 * reports degrees clockwise from the device's natural orientation, and the
 * display compensates by the negated angle, which is how the
 * display-rotation table below is built (the two tables agree on every
 * quadrant centre for both natural orientations).
 */

/** One exact window orientation: the four values an activity can be locked to. */
enum class VideoShownOrientation {
    PORTRAIT,
    LANDSCAPE,
    REVERSE_PORTRAIT,
    REVERSE_LANDSCAPE,
}

/** True for the two orientations whose long axis runs across the window. */
fun VideoShownOrientation.isLandscapeAxis(): Boolean =
    this == VideoShownOrientation.LANDSCAPE || this == VideoShownOrientation.REVERSE_LANDSCAPE

/** What the floating offer is doing right now. */
enum class RotateOfferPhase {
    /** Nothing is offered (matched, suppressed after No/time-out, or accepted). */
    NONE,

    /** The floating rotate button is up; it becomes the popup after the button timeout. */
    BUTTON,

    /** The "Would you like to rotate?" popup is up. */
    POPUP,
}

/**
 * Everything the offer needs. [shown] is the orientation the window is locked
 * to on the video stage; [physical] is the last *confirmed* (debounced)
 * physical orientation; [candidate] is the newest sensor quadrant still
 * waiting out the debounce. [suppressed] is the physical orientation the user
 * refused (No, or the popup timed out): nothing is offered for it again until
 * the physical orientation changes to something else.
 */
data class RotateOfferState(
    val shown: VideoShownOrientation,
    val phase: RotateOfferPhase = RotateOfferPhase.NONE,
    val physical: VideoShownOrientation? = null,
    val candidate: VideoShownOrientation? = null,
    val candidateSinceMs: Long = 0L,
    val buttonSinceMs: Long = 0L,
    val popupSinceMs: Long = 0L,
    val suppressed: VideoShownOrientation? = null,
) {
    val buttonVisible: Boolean get() = phase == RotateOfferPhase.BUTTON
    val popupVisible: Boolean get() = phase == RotateOfferPhase.POPUP
}

object VideoRotateLogic {

    /** A new physical quadrant must hold this long before it is confirmed. */
    const val DEBOUNCE_MS: Long = 500L

    /** Untouched button lifetime before the popup replaces it. */
    const val BUTTON_TIMEOUT_MS: Long = 5_000L

    /** Popup lifetime before it dismisses itself (and suppresses the offer). */
    const val POPUP_TIMEOUT_MS: Long = 5_000L

    /**
     * Hysteresis: a *new* quadrant is accepted only within this many degrees
     * of its centre (0/90/180/270), leaving a dead zone around each boundary.
     */
    const val HYSTERESIS_DEGREES: Int = 30

    /**
     * Sensor degrees (clockwise from the natural orientation, -1 when the
     * device lies flat) to the physical orientation they ask for, by nearest
     * quadrant centre. Null for an unknown/flat reading.
     */
    fun orientationForDegree(degrees: Int, naturalLandscape: Boolean): VideoShownOrientation? {
        if (degrees < 0) return null
        val quadrant = (((degrees % 360) + 45) / 90) % 4
        return if (naturalLandscape) {
            when (quadrant) {
                0 -> VideoShownOrientation.LANDSCAPE
                1 -> VideoShownOrientation.PORTRAIT
                2 -> VideoShownOrientation.REVERSE_LANDSCAPE
                else -> VideoShownOrientation.REVERSE_PORTRAIT
            }
        } else {
            when (quadrant) {
                0 -> VideoShownOrientation.PORTRAIT
                1 -> VideoShownOrientation.REVERSE_LANDSCAPE
                2 -> VideoShownOrientation.REVERSE_PORTRAIT
                else -> VideoShownOrientation.LANDSCAPE
            }
        }
    }

    /**
     * As [orientationForDegree], but a switch away from [previous] is accepted
     * only within [HYSTERESIS_DEGREES] of the new quadrant's centre; readings
     * in the dead zone (and flat/unknown readings) keep [previous].
     */
    fun orientationForDegree(
        degrees: Int,
        naturalLandscape: Boolean,
        previous: VideoShownOrientation?,
    ): VideoShownOrientation? {
        val naive = orientationForDegree(degrees, naturalLandscape) ?: return previous
        if (previous == null || naive == previous) return naive
        val centre = centreDegree(naive, naturalLandscape)
        val normalised = ((degrees % 360) + 360) % 360
        val distance = minOf(
            kotlin.math.abs(normalised - centre),
            360 - kotlin.math.abs(normalised - centre),
        )
        return if (distance <= HYSTERESIS_DEGREES) naive else previous
    }

    /** Sensor degrees of a quadrant's centre for the given natural orientation. */
    fun centreDegree(orientation: VideoShownOrientation, naturalLandscape: Boolean): Int =
        if (naturalLandscape) {
            when (orientation) {
                VideoShownOrientation.LANDSCAPE -> 0
                VideoShownOrientation.PORTRAIT -> 90
                VideoShownOrientation.REVERSE_LANDSCAPE -> 180
                VideoShownOrientation.REVERSE_PORTRAIT -> 270
            }
        } else {
            when (orientation) {
                VideoShownOrientation.PORTRAIT -> 0
                VideoShownOrientation.REVERSE_LANDSCAPE -> 90
                VideoShownOrientation.REVERSE_PORTRAIT -> 180
                VideoShownOrientation.LANDSCAPE -> 270
            }
        }

    /**
     * The shown orientation for a display rotation (0/90/180/270 clockwise
     * from natural, as `Surface.ROTATION_*` times 90) on a device whose
     * natural orientation is landscape or not. The glue pairs this with the
     * configuration axis to learn both the shown orientation and whether the
     * display is natural-landscape.
     */
    fun shownForDisplayRotation(rotationDegrees: Int, naturalLandscape: Boolean): VideoShownOrientation {
        val normalised = ((rotationDegrees % 360) + 360) % 360
        val quadrant = ((normalised + 45) / 90) % 4
        return if (naturalLandscape) {
            when (quadrant) {
                0 -> VideoShownOrientation.LANDSCAPE
                1 -> VideoShownOrientation.REVERSE_PORTRAIT
                2 -> VideoShownOrientation.REVERSE_LANDSCAPE
                else -> VideoShownOrientation.PORTRAIT
            }
        } else {
            when (quadrant) {
                0 -> VideoShownOrientation.PORTRAIT
                1 -> VideoShownOrientation.LANDSCAPE
                2 -> VideoShownOrientation.REVERSE_PORTRAIT
                else -> VideoShownOrientation.REVERSE_LANDSCAPE
            }
        }
    }

    /**
     * Whether a landscape-natural display is in play, from the two signals a
     * live window always has: the configuration axis ([configurationLandscape])
     * and the display rotation. At rotation 0/180 the configuration shows the
     * natural axis; at 90/270 it shows the swapped axis.
     */
    fun naturalLandscape(configurationLandscape: Boolean, displayRotationDegrees: Int): Boolean {
        val normalised = ((displayRotationDegrees % 360) + 360) % 360
        val quarterTurned = normalised == 90 || normalised == 270
        return if (quarterTurned) !configurationLandscape else configurationLandscape
    }

    /** Records the newest sensor quadrant; the debounce clock restarts on change. */
    fun onCandidate(state: RotateOfferState, candidate: VideoShownOrientation?, nowMs: Long): RotateOfferState {
        if (candidate == null || candidate == state.candidate) return state
        return state.copy(candidate = candidate, candidateSinceMs = nowMs)
    }

    /**
     * Advances the machine to [nowMs]: confirms a candidate held for
     * [DEBOUNCE_MS], and runs the button/popup timeouts unless an
     * accessibility aid is on (then nothing times out, and aid time does not
     * count towards a timeout that resumes afterwards).
     */
    fun tick(state: RotateOfferState, nowMs: Long, accessibilityAid: Boolean): RotateOfferState {
        var next = state
        val candidate = next.candidate
        if (candidate != null && candidate != next.physical &&
            nowMs - next.candidateSinceMs >= DEBOUNCE_MS
        ) {
            next = confirmPhysical(next, candidate, nowMs)
        }
        if (accessibilityAid) {
            next = when (next.phase) {
                RotateOfferPhase.BUTTON ->
                    if (nowMs - next.buttonSinceMs >= BUTTON_TIMEOUT_MS) {
                        next.copy(buttonSinceMs = nowMs)
                    } else {
                        next
                    }
                RotateOfferPhase.POPUP ->
                    if (nowMs - next.popupSinceMs >= POPUP_TIMEOUT_MS) {
                        next.copy(popupSinceMs = nowMs)
                    } else {
                        next
                    }
                RotateOfferPhase.NONE -> next
            }
        } else {
            next = when (next.phase) {
                RotateOfferPhase.BUTTON ->
                    if (nowMs - next.buttonSinceMs >= BUTTON_TIMEOUT_MS) {
                        next.copy(phase = RotateOfferPhase.POPUP, popupSinceMs = nowMs)
                    } else {
                        next
                    }
                RotateOfferPhase.POPUP ->
                    if (nowMs - next.popupSinceMs >= POPUP_TIMEOUT_MS) {
                        dismissSuppressed(next)
                    } else {
                        next
                    }
                RotateOfferPhase.NONE -> next
            }
        }
        return next
    }

    /**
     * The window is now shown as [shown] (locked at stage start, or rotated by
     * accepting the offer). A confirmed physical orientation that already
     * matches ends any offer; one that differs (and is not suppressed) starts
     * the button.
     */
    fun onShownChanged(state: RotateOfferState, shown: VideoShownOrientation, nowMs: Long): RotateOfferState {
        var next = state.copy(shown = shown)
        val physical = next.physical ?: return next
        next = when {
            physical == shown -> next.copy(
                phase = RotateOfferPhase.NONE,
                suppressed = null,
                buttonSinceMs = 0L,
                popupSinceMs = 0L,
            )
            next.suppressed == physical -> next.copy(phase = RotateOfferPhase.NONE)
            next.phase == RotateOfferPhase.NONE ->
                next.copy(phase = RotateOfferPhase.BUTTON, buttonSinceMs = nowMs)
            else -> next
        }
        return next
    }

    /** The floating button was tapped: the glue rotates; the offer is done. */
    fun onButtonTap(state: RotateOfferState): RotateOfferState = accepted(state)

    /** The popup's Yes was tapped: the glue rotates; the offer is done. */
    fun onYes(state: RotateOfferState): RotateOfferState = accepted(state)

    /**
     * The popup's No was tapped: the offer ends and this physical orientation
     * is not offered again until the physical orientation changes.
     */
    fun onNo(state: RotateOfferState): RotateOfferState = dismissSuppressed(state)

    private fun accepted(state: RotateOfferState): RotateOfferState =
        state.copy(
            phase = RotateOfferPhase.NONE,
            suppressed = null,
            buttonSinceMs = 0L,
            popupSinceMs = 0L,
        )

    private fun dismissSuppressed(state: RotateOfferState): RotateOfferState =
        state.copy(
            phase = RotateOfferPhase.NONE,
            suppressed = state.physical,
            buttonSinceMs = 0L,
            popupSinceMs = 0L,
        )

    private fun confirmPhysical(
        state: RotateOfferState,
        physical: VideoShownOrientation,
        nowMs: Long,
    ): RotateOfferState {
        if (physical == state.shown) {
            // Turned back to the shown orientation: any offer ends (the UI
            // fades it out), and a later turn away is a fresh offer.
            return state.copy(
                physical = physical,
                phase = RotateOfferPhase.NONE,
                suppressed = null,
                buttonSinceMs = 0L,
                popupSinceMs = 0L,
            )
        }
        if (state.suppressed == physical) {
            return state.copy(physical = physical, phase = RotateOfferPhase.NONE)
        }
        return when (state.phase) {
            // A fresh mismatch (or a new quadrant while the button is up)
            // (re)starts the button clock.
            RotateOfferPhase.NONE ->
                state.copy(physical = physical, phase = RotateOfferPhase.BUTTON, buttonSinceMs = nowMs)
            RotateOfferPhase.BUTTON ->
                state.copy(physical = physical, buttonSinceMs = nowMs)
            RotateOfferPhase.POPUP ->
                state.copy(physical = physical, popupSinceMs = nowMs)
        }
    }
}
