package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #532 follow-up: the engine rejection callback carries no attempt token, so
 * the tracker's contract is the only thing standing between a stale/duplicate
 * async rejection and the current video state. These pins run on the host JVM
 * (the coordinator itself needs Android).
 */
class SipVideoToggleTrackerTest {

    private val tracker = SipVideoToggleTracker()
    private val callId = "sip-1"

    @Test
    fun rejectionAfterCallEnd_isIgnored_andLeavesNoAttemptOrSequence() {
        val seq = tracker.begin(callId, capturedLocalVideo = false, expectsVerdict = true)
        tracker.commit(callId, seq)
        tracker.clear(callId) // call ended: clearSipActiveCall
        assertNull("late rejection after call end must be ignored", tracker.consumeRejection(callId))
        assertFalse(tracker.isPending(callId))
        // No sequence entry was reinserted by the ignored rejection: the next
        // attempt starts at the first token again (132e0589 re-bumped it).
        assertEquals(1L, tracker.begin(callId, capturedLocalVideo = false, expectsVerdict = true))
    }

    @Test
    fun duplicateRejection_isConsumedOnce() {
        val seq = tracker.begin(callId, capturedLocalVideo = true, expectsVerdict = true)
        tracker.commit(callId, seq)
        assertEquals(true, tracker.consumeRejection(callId))
        assertNull("second rejection has no pending attempt left", tracker.consumeRejection(callId))
        assertFalse(tracker.isPending(callId))
    }

    @Test
    fun staleRejection_cannotInvalidateTheNewerInFlightToggle() {
        // Attempt #1 is an upgrade left awaiting its async verdict.
        val first = tracker.begin(callId, capturedLocalVideo = false, expectsVerdict = true)
        tracker.commit(callId, first)
        // Attempt #2 is a plain "turn video off": it owes no verdict.
        val second = tracker.begin(callId, capturedLocalVideo = true, expectsVerdict = false)
        // The late #1 rejection must not consume #2 nor bump its sequence,
        // otherwise #2's optimistic commit would be skipped and #2 reverted.
        assertNull(tracker.consumeRejection(callId))
        assertTrue(tracker.isCurrent(callId, second))
        tracker.commit(callId, second)
        assertFalse(tracker.isPending(callId))
    }

    @Test
    fun synchronousRejection_invalidatesTheInFlightCommit() {
        val seq = tracker.begin(callId, capturedLocalVideo = false, expectsVerdict = true)
        // Runs inside the engine call, before the optimistic write.
        assertEquals(false, tracker.consumeRejection(callId))
        assertFalse(tracker.isCurrent(callId, seq))
        tracker.commit(callId, seq) // must stay a no-op, not resurrect the attempt
        assertFalse(tracker.isPending(callId))
        assertNull(tracker.consumeRejection(callId))
    }

    @Test
    fun asyncRejection_afterCommit_restoresTheCapturedFlag() {
        // e.g. an accepted remote upgrade kept local video on; the settled
        // StreamsRunning verdict arrives after the optimistic commit.
        val seq = tracker.begin(callId, capturedLocalVideo = true, expectsVerdict = true)
        tracker.commit(callId, seq)
        assertEquals(true, tracker.consumeRejection(callId))
        assertFalse(tracker.isPending(callId))
    }

    @Test
    fun nonUpgradeToggle_neverConsumesARejection() {
        // Turning video off (or declining a remote offer) cannot be rejected.
        val seq = tracker.begin(callId, capturedLocalVideo = true, expectsVerdict = false)
        tracker.commit(callId, seq)
        assertNull(tracker.consumeRejection(callId))
    }
}
