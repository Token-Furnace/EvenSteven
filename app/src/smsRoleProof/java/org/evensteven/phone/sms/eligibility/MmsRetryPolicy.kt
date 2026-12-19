package org.evensteven.phone.sms.eligibility

/**
 * Pure selection policy for automatic (silent) retries of pending
 * picture downloads (issue #42, #558 fix).
 *
 * Automatic retries happen on our own initiative at app start, so they
 * are deliberately narrow: only rows for a SIM that is still active,
 * only arrivals from the last [RETRY_WINDOW_S], and only when the row
 * was not attempted within [MIN_INTERVAL_MS]. Older or orphaned rows
 * stay pending (visible, tappable) instead of being fetched — and
 * failing loudly — forever. Explicit tap-to-retry does not use this
 * policy. No Android dependencies: unit-testable on the JVM.
 */
internal object MmsRetryPolicy {

    const val RETRY_WINDOW_S: Long = 7 * 86_400L
    const val MIN_INTERVAL_MS: Long = 300_000L

    /** One pending (m_type=130) provider row, as queried by MmsLive. */
    data class Pending(
        val row: Long,
        val subscriptionId: Int,
        val location: String,
        val dateSec: Long,
    )

    fun selectAutoRetry(
        rows: List<Pending>,
        activeSubscriptionIds: Set<Int>,
        nowMs: Long,
        lastAttemptMs: Map<Long, Long>,
    ): List<Pending> {
        val earliestSec = nowMs / 1000 - RETRY_WINDOW_S
        return rows.filter { pending ->
            pending.location.isNotBlank() &&
                pending.subscriptionId in activeSubscriptionIds &&
                pending.dateSec > earliestSec &&
                nowMs - (lastAttemptMs[pending.row] ?: 0L) >= MIN_INTERVAL_MS
        }
    }
}
