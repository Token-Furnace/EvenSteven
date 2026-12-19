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

    private fun pending(row: Long, sub: Int, daysAgo: Long, loc: String = "http://mmsc.example/$row") =
        MmsRetryPolicy.Pending(row, sub, loc, nowSec - daysAgo * 86_400L)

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
}
