package org.evensteven.phone.push

/**
 * Decision logic for retry delays after a wake attempt.
 *
 * Retries stop on success or when the ~5s raise service window is spent.
 * Android-free pure JVM utility.
 */
object PushWakeRetry {

    const val WAKE_RETRY_WINDOW_MS = 5_000L
    val RETRY_DELAYS_MS: List<Long> = listOf(250L, 500L, 1_000L, 2_000L)
    const val ERROR_FGS_START_DENIED = "fgs_start_denied"

    /** Dispatch succeeded, but the service exhausted its internal startForeground retries. */
    const val ERROR_FGS_START_FAILED = "fgs_start_failed"

    /**
     * Returns the delay for the given attempt, or null if:
     * - attempt is out of range (< 0 or >= RETRY_DELAYS_MS.size)
     * - elapsedMs < 0
     * - elapsedMs + delay > WAKE_RETRY_WINDOW_MS (would exceed the 5s window)
     */
    fun nextDelayMs(attempt: Int, elapsedMs: Long): Long? {
        if (attempt < 0 || attempt >= RETRY_DELAYS_MS.size) return null
        if (elapsedMs < 0) return null
        val delay = RETRY_DELAYS_MS[attempt]
        if (elapsedMs + delay > WAKE_RETRY_WINDOW_MS) return null
        return delay
    }

    /**
     * Builds the next PushRuntimeState after a wake attempt.
     *
     * Preserves active/connected/endpointUrl/statusDetail from previous state.
     * Sets lastWakeAtMs=nowMs, lastWakeOk=started, lastWakeError="" when started
     * else ERROR_FGS_START_DENIED.
     *
     * Retries stop on success (started=true) or when the ~5s raise window
     * is spent (elapsedMs near WAKE_RETRY_WINDOW_MS).
     */
    fun wakeState(previous: PushRuntimeState, nowMs: Long, started: Boolean): PushRuntimeState {
        return previous.copy(
            lastWakeAtMs = nowMs,
            lastWakeOk = started,
            lastWakeError = if (started) "" else ERROR_FGS_START_DENIED
        )
    }

    /**
     * Returns true when no further retry delay is available: either every
     * configured attempt was used or the raise window is spent.
     */
    fun retryExhausted(attempt: Int, elapsedMs: Long): Boolean {
        return nextDelayMs(attempt, elapsedMs) == null
    }

    /**
     * True while a scheduled retry may still start: the attempt must begin
     * inside the raise window.
     *
     * At fire time the only question is whether the window is already spent.
     * Re-validating a full delay there would be stricter than the window and
     * would skip a retry that is itself still legal (the last 2 s attempt
     * fires at ~3.75 s).
     */
    fun retryStartAllowed(elapsedMs: Long): Boolean {
        return elapsedMs >= 0 && elapsedMs <= WAKE_RETRY_WINDOW_MS
    }

    /**
     * Raise-window budget anchor: the later of wake receipt and a still-live
     * distributor bind.
     *
     * A bind older than the window lends no foreground importance any more,
     * so it is treated exactly like no bind at all (the wake receipt anchors
     * the budget for other exemptions). A stale bind must never suppress
     * every retry of a newer wake.
     */
    fun wakeWindowAnchorMs(sinceWakeMs: Long, bindAgeMs: Long?): Long {
        if (bindAgeMs == null || bindAgeMs > WAKE_RETRY_WINDOW_MS) return sinceWakeMs
        return maxOf(sinceWakeMs, bindAgeMs)
    }

    /**
     * Builds the next PushRuntimeState after SipForegroundService exhausted its
     * in-service startForeground retries and stopped itself.
     *
     * Dispatch had succeeded, so [wakeState] recorded success; this corrects
     * only the outcome/category and keeps the recorded wake time and every
     * non-wake field.
     */
    fun terminalFailureState(previous: PushRuntimeState): PushRuntimeState {
        return previous.copy(
            lastWakeOk = false,
            lastWakeError = ERROR_FGS_START_FAILED
        )
    }
}
