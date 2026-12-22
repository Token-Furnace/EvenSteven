package org.evensteven.phone.ring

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
 * follows every retry, so each request re-arms the window for its call token.
 */
object RingSilenceEcho {
    /**
     * How long after our own request a callback for the same call token is
     * still treated as its echo.
     *
     * Evidence: Samsung/AOSP deliver the echo 40-170 ms after the request;
     * retries run 700 ms and 1500 ms after the first one and each re-arms this
     * window, so 2000 ms covers every echo with room for main-thread
     * scheduling delay. A genuine user press during the window is ignored (the
     * platform ringer is already silenced by us then; a second press outside
     * the window is honored) - never ring against a user who pressed twice.
     */
    const val ECHO_WINDOW_MS = 2000L

    /** The last silence request we made, for one call token. */
    data class Request(val callToken: String, val requestedAtMs: Long)

    enum class Verdict { ECHO, USER }

    /**
     * [callbackToken] is the call the platform silenced, [request] our last own
     * request (null when we made none), [nowMs] a monotonic clock.
     */
    fun classify(callbackToken: String?, request: Request?, nowMs: Long): Verdict {
        if (callbackToken == null || request == null) return Verdict.USER
        if (callbackToken != request.callToken) return Verdict.USER
        val ageMs = nowMs - request.requestedAtMs
        // A negative age means a bogus clock: honor the callback, silence wins
        // over an unexpected ring.
        return if (ageMs in 0 until ECHO_WINDOW_MS) Verdict.ECHO else Verdict.USER
    }
}
