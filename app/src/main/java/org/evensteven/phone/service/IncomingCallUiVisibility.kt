package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow

/** #967: whether the call screen (InCallActivity) is on screen right now. */
object IncomingCallUiVisibility {
    val visible = MutableStateFlow(false)
}

/**
 * #967: an incoming call goes on the heads-up (IMPORTANCE_HIGH) channel only
 * while the call screen is not showing; over that screen the banner would hide
 * the caller. The quiet channel keeps the notification in the shade.
 */
fun useHeadsUpCallChannel(isIncoming: Boolean, callScreenVisible: Boolean): Boolean =
    isIncoming && !callScreenVisible

/** #967, #1058: where one notification id shows its ringing call, across re-posts. */
class IncomingBannerState {
    private var callId: String? = null
    private var quiet = false
    private var postedHeadsUp: Boolean? = null

    /** [cancelFirst]: Android takes a banner off the screen only when its notification is removed. */
    data class Placement(val headsUp: Boolean, val cancelFirst: Boolean)

    /**
     * [wouldReopenScreen]: display off or locked. A banner raised again then fires
     * the full-screen intent and reopens the screen the user just left, so a call
     * that is already quiet stays quiet.
     */
    fun place(callId: String, isIncoming: Boolean, callScreenVisible: Boolean, wouldReopenScreen: Boolean): Placement {
        val keepQuiet = quiet && callId == this.callId && wouldReopenScreen
        val headsUp = !keepQuiet && useHeadsUpCallChannel(isIncoming, callScreenVisible)
        val placement = Placement(headsUp, cancelFirst = postedHeadsUp != null && postedHeadsUp != headsUp)
        this.callId = callId
        quiet = isIncoming && !headsUp
        postedHeadsUp = headsUp
        return placement
    }

    fun cleared() {
        callId = null
        quiet = false
        postedHeadsUp = null
    }
}
