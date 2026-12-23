package org.evensteven.phone.telecom

/**
 * #1056: Telecom repeats its whole audio state on every hold, resume and route change.
 * The app's own mute does not always reach Telecom (no bound in-call service), so such a
 * repeat says "not muted" and would switch the microphone back on in the middle of a swap.
 * Only a change of Telecom's own value is a mute request from a headset, car or the system.
 */
internal class TelecomMuteChange {
    private var last = false

    fun changed(muted: Boolean): Boolean = (muted != last).also { last = muted }
}
