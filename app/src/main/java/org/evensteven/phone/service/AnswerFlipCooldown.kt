package org.evensteven.phone.service

import android.os.SystemClock

/**
 * #1178-cell answer-cooldown window for app-funnel cellular answers.
 *
 * Answering a cellular call dispatches Telecom's answer-time mute(false)
 * policy flip synchronously inside the answer dispatch (ActionAnswerCall
 * fires onIncomingCallAnswered -> CallAudioManager.mute(false) before
 * Connection.onAnswer). The flip's service-wide true->false echo re-arms the
 * genuine-unmute origin marker AFTER the answer-entry clear and BEFORE the
 * artefact false re-deliveries on a muted SIP call consume it, blessing the
 * artefact and forward-unmuting a muted call. While the window opened by
 * [arm] is open those echoes are artefacts of the answer itself, never a
 * genuine unmute origin: [echoArtefact] reports true and the caller keeps the
 * marker down. The window settles on the answer's first primary-leg
 * re-delivery once its flip echo has passed ([settleReady]); pre-flip
 * re-deliveries (the answer's own hold of the active call) must NOT close it.
 * [WINDOW_MS] expiry backstops a leaked window (answer without platform flip).
 *
 * Fail-safe direction: a genuine headset/system unmute racing the window is
 * dropped with it (suppressed + bounded re-push), never wrongly unmutes; the
 * user re-toggles. After the window closes the echo marks the genuine
 * transition exactly as before.
 */
object AnswerFlipCooldown {

    /** Backstop expiry only; the window settles on the answer's first
     * primary-leg re-delivery after its flip echo, normally milliseconds. */
    const val WINDOW_MS = 2000L

    private var armedAt: Long = 0L
    private var flipEchoSeen: Boolean = false

    /** Opens the cooldown: right after the cellular answer entry clear,
     * before the answer dispatch whose platform flip owns the window. */
    fun arm(now: Long = SystemClock.elapsedRealtime()) {
        armedAt = now
        flipEchoSeen = false
    }

    fun open(now: Long): Boolean {
        val armed = armedAt
        if (armed == 0L) return false
        if (now - armed >= WINDOW_MS) {
            armedAt = 0L
            flipEchoSeen = false
            return false
        }
        return true
    }

    /** A service-wide true->false echo while the window is open: artefact of
     * the answer flip (or a genuine unmute racing it). True eats the echo's
     * marker blessing; the caller keeps the origin marker down. */
    fun echoArtefact(now: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!open(now)) return false
        flipEchoSeen = true
        return true
    }

    /** True once the window's flip echo has passed: the answer's first
     * primary-leg re-delivery may settle the window. */
    fun settleReady(): Boolean = flipEchoSeen

    /** Closes the window. */
    fun settle() {
        armedAt = 0L
        flipEchoSeen = false
    }
}
