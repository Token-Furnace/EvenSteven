package org.evensteven.phone.service.mlkit

/**
 * Bounded retry policy for AICore BUSY errors (#834, DESIGN-D 3): capped
 * attempts, exponential backoff that honours the SDK's retryDelay, and a
 * record of every attempt - a BUSY error is never a silent drop.
 */
data class MlKitBackoffPolicy(
    val maxRetries: Int = 5,
    val baseDelayMs: Long = 250L,
    val maxDelayMs: Long = 5_000L,
) {
    init {
        require(maxRetries >= 0) { "maxRetries must be >= 0" }
        require(baseDelayMs >= 0) { "baseDelayMs must be >= 0" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs" }
    }

    /** Delay before retry [attempt] (1-based); the SDK's retry delay wins when larger. */
    fun delayFor(attempt: Int, sdkRetryDelayMs: Long): Long {
        val exponential =
            if (attempt <= 0) baseDelayMs
            else baseDelayMs shl (attempt - 1).coerceAtMost(20)
        return maxOf(exponential, sdkRetryDelayMs).coerceIn(0L, maxDelayMs)
    }
}
