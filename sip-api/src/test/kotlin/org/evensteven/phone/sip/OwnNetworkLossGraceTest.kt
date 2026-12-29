package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1241 owner decision: when the app knows the phone lost its OWN
 * network, wait about 30 seconds from the loss before ending the call.
 *
 * These are the focused verifier timer interactions, at the pure policy seam
 * (host-testable, monotonic clock supplied by the caller):
 *
 * - loss restored before the wait -> the call survives (no premature end);
 * - a 22 s restore still survives (today the ringing path ends at 16.1 s and
 *   the active path at ~19 s - both covered below by the hold window);
 * - continuous loss ~30 s -> the end is owed ~30 s from the loss, not sooner;
 * - duplicate loss neither restarts nor extends the single timer;
 * - recovery cancels the stale timer; only a new loss re-arms.
 */
class OwnNetworkLossGraceTest {

    private fun grace(waitMs: Long = OwnNetworkLossGrace.DEFAULT_WAIT_MS) = OwnNetworkLossGrace(waitMs)

    @Test
    fun waitIsAboutThirtySecondsFromLoss() {
        assertEquals(30_000L, OwnNetworkLossGrace.DEFAULT_WAIT_MS)
        val g = grace()
        g.onLocalLoss(0L)
        // Inside the window the loss-driven end is held.
        assertTrue(g.holdsEnd(29_999L))
        assertTrue(g.isArmed())
        // At expiry the end is owed, not held.
        assertFalse(g.holdsEnd(30_000L))
        assertTrue(g.expired(30_000L))
        assertTrue(g.expired(60_000L))
    }

    @Test
    fun lossRestoredAtElevenToFourteenSecondsBeforeWaitCallSurvives() {
        for (restoreMs in listOf(11_000L, 12_000L, 13_000L, 14_000L)) {
            val g = grace()
            g.onLocalLoss(0L)
            // No premature end while the loss lasts.
            assertTrue("hold at $restoreMs", g.holdsEnd(restoreMs - 1L))
            // Network back before the wait cancels the pending end.
            g.onNetworkBack(restoreMs)
            assertFalse("cancelled at $restoreMs", g.isArmed())
            assertFalse(g.holdsEnd(restoreMs))
            assertFalse(g.expired(restoreMs))
            assertFalse(g.expired(60_000L))
        }
    }

    @Test
    fun twentyTwoSecondRestoreStillSurvives() {
        val g = grace()
        g.onLocalLoss(0L)
        // The ringing path ends at 16.1 s and the active path at ~19 s today;
        // inside the grace window both must stay held past those instants.
        assertTrue(g.holdsEnd(16_100L))
        assertTrue(g.holdsEnd(19_000L))
        assertTrue(g.holdsEnd(21_999L))
        g.onNetworkBack(22_000L)
        assertFalse(g.isArmed())
        assertFalse(g.expired(22_000L))
    }

    @Test
    fun continuousLossEndsOwedAboutThirtySecondsFromLoss() {
        val g = grace()
        g.onLocalLoss(0L)
        // The end must not be owed at the old premature instants.
        assertTrue(g.holdsEnd(16_100L))
        assertTrue(g.holdsEnd(19_000L))
        assertFalse(g.expired(16_100L))
        assertFalse(g.expired(19_000L))
        // Owed only ~30 s from the loss.
        assertTrue(g.expired(30_000L))
        assertFalse(g.holdsEnd(30_000L))
    }

    @Test
    fun duplicateLossDoesNotRestartOrExtendSingleTimer() {
        val g = grace()
        g.onLocalLoss(10_000L)
        val lossInstant = g.lossInstantMs()
        assertEquals(10_000L, lossInstant)
        // A burst of duplicate loss reports while armed changes nothing.
        g.onLocalLoss(10_001L)
        g.onLocalLoss(12_000L)
        g.onLocalLoss(25_000L)
        assertEquals(10_000L, g.lossInstantMs())
        // The window still expires ~30 s from the FIRST loss, not extended.
        assertTrue(g.holdsEnd(39_999L))
        assertFalse(g.holdsEnd(40_000L))
        assertTrue(g.expired(40_000L))
        assertFalse(g.expired(39_999L))
    }

    @Test
    fun recoveryCancelsStaleTimerAndOnlyNewLossReArms() {
        val g = grace()
        g.onLocalLoss(0L)
        g.onNetworkBack(5_000L)
        assertFalse(g.isArmed())
        assertFalse(g.holdsEnd(5_000L))
        assertFalse(g.expired(5_000L))
        // The stale timer must not fire later.
        assertFalse(g.expired(30_000L))
        assertFalse(g.expired(60_000L))
        // A new loss re-arms from its own instant.
        g.onLocalLoss(60_000L)
        assertEquals(60_000L, g.lossInstantMs())
        assertTrue(g.holdsEnd(89_999L))
        assertFalse(g.holdsEnd(90_000L))
        // And it cancels again on recovery.
        g.onNetworkBack(70_000L)
        assertFalse(g.expired(90_000L))
    }

    @Test
    fun idleGraceHoldsNothing() {
        val g = grace()
        assertFalse(g.isArmed())
        assertFalse(g.holdsEnd(0L))
        assertFalse(g.holdsEnd(1_000L))
        assertFalse(g.expired(1_000L))
        g.reset()
        assertFalse(g.isArmed())
    }

    @Test
    fun resetClearsArmedTimer() {
        val g = grace()
        g.onLocalLoss(0L)
        g.reset()
        assertFalse(g.isArmed())
        assertFalse(g.holdsEnd(10_000L))
        assertFalse(g.expired(10_000L))
    }
}
