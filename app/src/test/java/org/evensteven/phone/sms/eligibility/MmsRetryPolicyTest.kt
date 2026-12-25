package org.evensteven.phone.sms.eligibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exact S25 failure behind the #558 hold: automatic retry took 9
 * old pending rows belonging to a SIM that was no longer active,
 * raised a false "Picture download failed" alert for each, and would
 * have repeated every throttle window. Automatic (silent) retry must
 * select none of those rows — only recent rows on an active SIM.
 */
class MmsRetryPolicyTest {

    private val nowMs = 1_700_000_000_000L
    private val nowSec = nowMs / 1000
    private val active = setOf(1)
    // Arbitrary monotonic base (elapsedRealtime-like), deliberately not the
    // wall epoch so the jump-tolerant path is selected.
    private val monoNow = 5_000_000_000L

    private fun pending(row: Long, sub: Int, daysAgo: Long, loc: String = "http://mmsc.example/$row") =
        MmsRetryPolicy.Pending(row, sub, loc, nowSec - daysAgo * 86_400L)

    private fun selectWithClocks(
        rows: List<MmsRetryPolicy.Pending>,
        wallNowMs: Long,
        monoNowMs: Long,
        lastAttemptMono: Map<Long, Long> = emptyMap(),
        firstSeenMono: Map<Long, Long> = emptyMap(),
    ) = MmsRetryPolicy.selectAutoRetry(
        rows,
        active,
        wallNowMs,
        lastAttemptMono,
        monoNowMs,
        firstSeenMono,
    )

    @Test
    fun oldRowsOfInactiveSim_areNeverAutoRetried() {
        // The S25 case: 9 old rows (8..30 days), SIM 2 no longer active.
        val rows = (1L..9L).map { pending(it, sub = 2, daysAgo = 7 + it) }
        val selected = MmsRetryPolicy.selectAutoRetry(rows, active, nowMs, emptyMap())
        assertTrue(selected.isEmpty())
    }

    @Test
    fun recentRowOnActiveSim_isSelected() {
        val rows = listOf(pending(1, sub = 1, daysAgo = 1))
        assertEquals(rows, MmsRetryPolicy.selectAutoRetry(rows, active, nowMs, emptyMap()))
    }

    @Test
    fun oldRowOnActiveSim_isExcludedByWindow() {
        val rows = listOf(pending(1, sub = 1, daysAgo = 8))
        assertTrue(MmsRetryPolicy.selectAutoRetry(rows, active, nowMs, emptyMap()).isEmpty())
    }

    @Test
    fun windowBoundaryIsStrict() {
        val atBoundary = MmsRetryPolicy.Pending(1, 1, "http://x", nowSec - MmsRetryPolicy.RETRY_WINDOW_S)
        val justInside = MmsRetryPolicy.Pending(2, 1, "http://x", nowSec - MmsRetryPolicy.RETRY_WINDOW_S + 1)
        val selected = MmsRetryPolicy.selectAutoRetry(listOf(atBoundary, justInside), active, nowMs, emptyMap())
        assertEquals(listOf(justInside), selected)
    }

    @Test
    fun blankLocationAndRecentAttempt_areExcluded() {
        val blankLoc = pending(1, sub = 1, daysAgo = 0, loc = " ")
        val justTried = pending(2, sub = 1, daysAgo = 0)
        val dueAgain = pending(3, sub = 1, daysAgo = 0)
        val attempts = mapOf(
            2L to nowMs - 60_000L,                    // 1 minute ago: throttled
            3L to nowMs - MmsRetryPolicy.MIN_INTERVAL_MS, // exactly due
        )
        val selected = MmsRetryPolicy.selectAutoRetry(listOf(blankLoc, justTried, dueAgain), active, nowMs, attempts)
        assertEquals(listOf(dueAgain), selected)
    }

    @Test
    fun mixedS25Store_selectsOnlyTheFreshActiveRow() {
        val fresh = pending(10, sub = 1, daysAgo = 0)
        val rows = listOf(
            pending(1, sub = 2, daysAgo = 20),   // old + inactive SIM (the 9-row case)
            pending(2, sub = 2, daysAgo = 1),    // recent but SIM gone
            pending(3, sub = 1, daysAgo = 30),   // active SIM but carrier-expired
            fresh,                               // the one legitimate auto-retry
        )
        assertEquals(listOf(fresh), MmsRetryPolicy.selectAutoRetry(rows, active, nowMs, emptyMap()))
    }

    // --- issue #607: deterministic wall-clock jump cases --------------------

    @Test
    fun forwardWallJumpKeepsRowWithRecentMonotonicStamps() {
        // Wall jumps +8d; the row was 1d old before the jump (9d apparent
        // after) but was first seen 1 min ago and attempted ~7 min ago in
        // monotonic time, so it must stay auto-retryable.
        val row = pending(1, sub = 1, daysAgo = 1)
        val jumpedWallNow = nowMs + 8L * 86_400_000L
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = jumpedWallNow,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 400_000L),
            firstSeenMono = mapOf(1L to monoNow - 60_000L),
        )
        assertEquals(listOf(row), selected)
    }

    @Test
    fun forwardWallJumpKeepsRowWithMonotonicLastAttemptOnly() {
        // No first-seen stamp, but a monotonic last attempt younger than the
        // window is still monotonic evidence against the wall jump.
        val row = pending(1, sub = 1, daysAgo = 1)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs + 8L * 86_400_000L,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 400_000L),
        )
        assertEquals(listOf(row), selected)
    }

    @Test
    fun forwardWallJumpDoesNotBypassMinInterval() {
        // Even with the window satisfied monotonicly, a row attempted 1 min
        // ago must stay throttled across a forward jump.
        val row = pending(1, sub = 1, daysAgo = 0)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs + 8L * 86_400_000L,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 60_000L),
            firstSeenMono = mapOf(1L to monoNow - 600_000L),
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun backwardWallJumpKeepsMonotonicInterval() {
        // Wall jumps back 8d; the row looks future-dated (window would keep
        // it) but was attempted 1 min ago monotonic ago, so it must throttle.
        val row = pending(1, sub = 1, daysAgo = 0)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs - 8L * 86_400_000L,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 60_000L),
            firstSeenMono = mapOf(1L to monoNow - 600_000L),
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun backwardWallJumpStillAllowsDueRow() {
        // Same backward jump, but the monotonic interval has long elapsed.
        val row = pending(1, sub = 1, daysAgo = 0)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs - 8L * 86_400_000L,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - MmsRetryPolicy.MIN_INTERVAL_MS - 1_000L),
            firstSeenMono = mapOf(1L to monoNow - 600_000L),
        )
        assertEquals(listOf(row), selected)
    }

    @Test
    fun trulyOldRowExpiresWhenBothClocksAgree() {
        val row = pending(1, sub = 1, daysAgo = 8)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 8L * 86_400_000L),
            firstSeenMono = mapOf(1L to monoNow - 8L * 86_400_000L),
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun trulyOldRowExpiresAcrossForwardJump() {
        // Monotonic time independently proves the row is >7d old, so a forward
        // wall jump must not resurrect it.
        val row = pending(1, sub = 1, daysAgo = 8)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs + 8L * 86_400_000L,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 8L * 86_400_000L),
            firstSeenMono = mapOf(1L to monoNow - 8L * 86_400_000L),
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun futureDatedRowIsRetryableNow() {
        // Backward jump can make a recent row's date look future-dated; it
        // must be treated as inside the window, not expired.
        val row = MmsRetryPolicy.Pending(1, 1, "http://x", nowSec + 86_400L)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs - 8L * 86_400_000L,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - MmsRetryPolicy.MIN_INTERVAL_MS - 1_000L),
            firstSeenMono = mapOf(1L to monoNow - 600_000L),
        )
        assertEquals(listOf(row), selected)
    }

    @Test
    fun rowWithoutMonotonicStampsUsesWallFallback() {
        // Direct-caller fallback: with no monotonic stamp the policy has no
        // monotonic evidence and lets the wall clock decide (provider store
        // is wall-only). MmsLive never passes an unstamped pending row (it
        // backfills a process-start lower bound), so this is the pure-policy
        // path; in-process jumps are covered above, where rows carry stamps.
        val row = pending(1, sub = 1, daysAgo = 8)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs + 8L * 86_400_000L,
            monoNowMs = monoNow,
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun preExistingRowExpiresOnceProcessUptimeExceedsWindow() {
        // Row predates the process: its only durable-enough monotonic stamp is
        // the process start (lower bound). The attempt is DUE (older than
        // MIN_INTERVAL_MS) so only the window can exclude the row: the
        // unrefreshed first-seen lower bound proves >7d and expires it
        // — no infinite retry.
        val processStart = monoNow - 8L * 86_400_000L
        val row = pending(1, sub = 1, daysAgo = 30)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - MmsRetryPolicy.MIN_INTERVAL_MS - 1_000L),
            firstSeenMono = mapOf(1L to processStart),
        )
        assertTrue(selected.isEmpty())
    }

    @Test
    fun preExistingRowYoungerThanProcessUptimeIsKept() {
        // Cross-reboot trade-off: a truly old row that predates the process
        // cannot be proven old until the process has been up longer than the
        // window; the process-start lower bound keeps it (over-retry, not a
        // silent stop) during that time. MmsLive supplies this lower bound.
        val processStart = monoNow - 600_000L
        val row = pending(1, sub = 1, daysAgo = 30)
        val selected = selectWithClocks(
            listOf(row),
            wallNowMs = nowMs,
            monoNowMs = monoNow,
            lastAttemptMono = mapOf(1L to monoNow - 400_000L),
            firstSeenMono = mapOf(1L to processStart),
        )
        assertEquals(listOf(row), selected)
    }
}
