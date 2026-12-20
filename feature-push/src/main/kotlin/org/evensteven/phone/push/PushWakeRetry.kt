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
}
