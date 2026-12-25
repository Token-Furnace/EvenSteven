package org.evensteven.phone.sms.eligibility

/**
 * Pure selection policy for automatic (silent) retries of pending
 * picture downloads (issue #42, #558 fix, #607 clock-jump tolerance).
 *
 * Automatic retries happen on our own initiative at app start, so they
 * are deliberately narrow: only rows for a SIM that is still active,
 * only arrivals from the last [RETRY_WINDOW_S], and only when the row
 * was not attempted within [MIN_INTERVAL_MS]. Older or orphaned rows
 * stay pending (visible, tappable) instead of being fetched — and
 * failing loudly — forever. Explicit tap-to-retry does not use this
 * policy. No Android dependencies: unit-testable on the JVM.
 *
 * Clock model (issue #607):
 *  - The provider `date` column is wall-clock seconds and is the only
 *    persisted timestamp; there is no attempt/arrival stamp in the MMS
 *    store. MmsLive therefore keeps last-attempt and first-seen stamps
 *    in memory, in monotonic time (SystemClock.elapsedRealtime).
 *  - The retry interval must use monotonic time: a backward wall jump
 *    must not make a recent attempt look undue forever.
 *  - The 7-day window must not be expired by a forward wall jump alone:
 *    a row is expired only when the wall clock AND monotonic time agree
 *    that it is older than the window. A row with no monotonic stamp at
 *    all falls back to the wall clock (direct callers/tests); MmsLive
 *    supplies every pending row a stamp (creation time, or the process
 *    start as a lower bound for rows predating the process), so the
 *    cross-reboot cost is bounded over-retry until process uptime exceeds
 *    the window, not a silent stop. Monotonic time resets on boot and the
 *    provider schema has no arrival column, so a truly old row that
 *    predates the process cannot be proven old before the process has
 *    been up longer than the window.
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

    /**
     * Select rows that may be fetched silently.
     *
     * [nowMs] is the wall clock (aging the persisted `date` column).
     * [lastAttemptMs] and [firstSeenMonoMs] are monotonic in-process
     * stamps; [monotonicNowMs] is the monotonic "now" (normally
     * SystemClock.elapsedRealtime).
     *
     * The original 4-argument wall-clock contract is preserved exactly:
     * omitting [monotonicNowMs] (default [nowMs]) and
     * [firstSeenMonoMs] (default empty) selects the legacy wall-only
     * path. Production always passes elapsedRealtime, which is never the
     * epoch wall value, so it selects the jump-tolerant path.
     */
    fun selectAutoRetry(
        rows: List<Pending>,
        activeSubscriptionIds: Set<Int>,
        nowMs: Long,
        lastAttemptMs: Map<Long, Long>,
        monotonicNowMs: Long = nowMs,
        firstSeenMonoMs: Map<Long, Long> = emptyMap(),
    ): List<Pending> {
        val monotonicMode = monotonicNowMs != nowMs || firstSeenMonoMs.isNotEmpty()
        return if (monotonicMode) {
            selectAutoRetryMonotonic(
                rows,
                activeSubscriptionIds,
                nowMs,
                lastAttemptMs,
                monotonicNowMs,
                firstSeenMonoMs,
            )
        } else {
            selectAutoRetryWall(rows, activeSubscriptionIds, nowMs, lastAttemptMs)
        }
    }

    /** Legacy path: original wall-clock window + interval, unchanged semantics. */
    private fun selectAutoRetryWall(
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

    private fun selectAutoRetryMonotonic(
        rows: List<Pending>,
        activeSubscriptionIds: Set<Int>,
        wallNowMs: Long,
        lastAttemptMonoMs: Map<Long, Long>,
        monotonicNowMs: Long,
        firstSeenMonoMs: Map<Long, Long>,
    ): List<Pending> {
        val windowMs = RETRY_WINDOW_S * 1000L
        return rows.filter { pending ->
            if (pending.location.isBlank()) return@filter false
            if (pending.subscriptionId !in activeSubscriptionIds) return@filter false
            if (!withinWindow(
                    pending,
                    wallNowMs,
                    monotonicNowMs,
                    firstSeenMonoMs[pending.row],
                    lastAttemptMonoMs[pending.row],
                    windowMs,
                )
            ) return@filter false

            val lastAttempt = lastAttemptMonoMs[pending.row]
            // Missing stamp = never attempted in this process => due, as before.
            lastAttempt == null || monotonicNowMs - lastAttempt >= MIN_INTERVAL_MS
        }
    }

    /**
     * Window test: keep when the wall clock says the row is inside the
     * window (this also admits future-dated rows after a backward jump).
     * When the wall clock says the row is older than the window, expire
     * only if monotonic time proves it is old too. A row with no monotonic
     * stamp has no monotonic evidence, so the wall clock decides (direct
     * callers/tests; MmsLive backfills a stamp for every pending row).
     */
    private fun withinWindow(
        pending: Pending,
        wallNowMs: Long,
        monotonicNowMs: Long,
        firstSeenMonoMs: Long?,
        lastAttemptMonoMs: Long?,
        windowMs: Long,
    ): Boolean {
        val wallAgeMs = wallNowMs - pending.dateSec * 1000L
        if (wallAgeMs < windowMs) return true // strict, matches legacy boundary
        val stamps = listOfNotNull(firstSeenMonoMs, lastAttemptMonoMs)
        if (stamps.isEmpty()) return false // no monotonic evidence: wall decides
        // Earliest known stamp is a lower bound on row age; only an age
        // beyond the window proven monotonic may expire the row.
        val monotonicAgeMs = monotonicNowMs - stamps.min()
        return monotonicAgeMs < windowMs
    }
}
