package org.evensteven.phone.ring

import org.evensteven.phone.ui.ring.RingSilenceRetries

/**
 * #844: decides whether an InCallService silence callback is the echo of the
 * app's OWN `TelecomManager.silenceRinger()` request or a real user/system
 * silence.
 *
 * S25 evidence (issue #844 comment 2026-12-22 18:25Z, build c618bbff): 40-170 ms
 * after the app silenced the platform ringer and started its own tone, Telecom
 * delivered `onSilenceRinger()` to EvenStevenInCallService; the app took that
 * echo for a user silence, stopped its tone and latched the call as silenced -
 * so a SIM line with any non-default policy alerted nobody. The same echo
 * follows every request, and requests can overlap (a retry, or a new call), so
 * each accepted request excuses exactly one callback. The callback names no
 * call, so requests are matched by order, not by call.
 *
 * Telecom reports ONE silence to several [Listener]s: besides the
 * InCallService it calls `Connection.onSilence()` of every ringing connection
 * (AOSP: CallAudioManager.silenceRingers), so a request made for a SIM call
 * also reaches a SIP call that rings beside it. Each listener therefore has its
 * own echo; one listener's echo must not use up or miss the other's.
 */
class RingSilenceEcho {
    /** Who hears about a silence request. */
    enum class Listener { IN_CALL_SERVICE, SIP_CONNECTION }

    enum class Verdict { ECHO, USER }

    private val pendingRequestsMs = Listener.entries.associateWith { ArrayDeque<Long>() }

    /** Record our own request at [nowMs] (monotonic) before making it. */
    fun onRequest(nowMs: Long) {
        pendingRequestsMs.values.forEach { it.addLast(nowMs) }
    }

    /** Telecom refused the latest request, so it has no echo. */
    fun onRequestRefused() {
        pendingRequestsMs.values.forEach { it.removeLastOrNull() }
    }

    /**
     * Judges a silence callback to [listener] at [nowMs]. A user press that overtakes a
     * pending echo is taken for it, and the echo then silences the call.
     */
    fun onCallback(listener: Listener, nowMs: Long): Verdict {
        val pending = pendingRequestsMs.getValue(listener)
        // A negative age means a bogus clock: honor the callback, silence wins
        // over an unexpected ring.
        pending.removeAll { nowMs - it !in 0 until ECHO_WINDOW_MS }
        return if (pending.removeFirstOrNull() != null) Verdict.ECHO else Verdict.USER
    }

    companion object {
        /**
         * How long a request waits for its echo. Evidence: 40-170 ms on the
         * S25; the rest is room for a slow phone's busy main thread. Shorter
         * than the retry gaps (RingSilenceRetries).
         */
        const val ECHO_WINDOW_MS = 600L
    }
}
