package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import org.evensteven.phone.sip.CauseChain

/** #967: whether the call screen (InCallActivity) is on screen right now. */
object IncomingCallUiVisibility {
    val visible = MutableStateFlow(false)

    /** #833: the failed call its banner shows right now, null when it shows none. */
    val failureBanner = MutableStateFlow<CauseChain?>(null)
}

/**
 * #833: how many MainActivity instances are started. Counted, because Android
 * may start a second instance before it stops the first.
 */
object MainScreenVisibility {
    val started = MutableStateFlow(0)
}

/**
 * #967: an incoming call goes on the heads-up (IMPORTANCE_HIGH) channel only
 * while the call screen is not showing; over that screen the banner would hide
 * the caller. The quiet channel keeps the notification in the shade.
 */
fun useHeadsUpCallChannel(isIncoming: Boolean, callScreenVisible: Boolean): Boolean =
    isIncoming && !callScreenVisible
