package org.evensteven.phone.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 (DESIGN-C 3.3/6.1 tests a+b): the epoch/tombstone policy that keeps a
 * late transcript write from resurrecting a deleted call. In v1 the atomic
 * row+transcript insert makes the real race unreachable; this pins the guard
 * itself as the policy protecting the future append-to-existing-row path.
 *
 * Acceptance-C row mapping: R2 (transcript stored with the call and deleted
 * with it) -> tests 6a "delete call while finals in flight" and 6b
 * "clear-all then late callback".
 */
class TranscriptWriteGuardTest {

    @Test
    fun freshGuardAllowsWrite() {
        val guard = TranscriptWriteGuard()
        assertTrue(guard.mayWrite(callId = 7L, capturedEpoch = guard.currentEpoch()))
    }

    @Test
    fun deleteWhileFinalsInFlightRejectsTranscript() {
        // Test (a): "delete call while finals in flight" - the writer captured
        // the epoch, then a delete bumped it before the write transaction.
        val guard = TranscriptWriteGuard()
        val captured = guard.currentEpoch()
        guard.bumpEpoch()
        assertFalse(guard.mayWrite(callId = 7L, capturedEpoch = captured))
    }

    @Test
    fun clearAllThenLateCallbackRejectsTranscript() {
        // Test (b): "clear-all then late callback" - same policy, no call id
        // needed: any epoch change invalidates every captured write.
        val guard = TranscriptWriteGuard()
        val first = guard.currentEpoch()
        guard.bumpEpoch()
        guard.bumpEpoch()
        assertFalse(guard.mayWrite(callId = 1L, capturedEpoch = first))
        // A new capture after the wipes is allowed again.
        assertTrue(guard.mayWrite(callId = 9L, capturedEpoch = guard.currentEpoch()))
    }

    @Test
    fun tombstonedCallIdIsRejectedEvenAtCurrentEpoch() {
        val guard = TranscriptWriteGuard()
        guard.tombstone(42L)
        assertFalse(guard.mayWrite(callId = 42L, capturedEpoch = guard.currentEpoch()))
        assertTrue(guard.mayWrite(callId = 43L, capturedEpoch = guard.currentEpoch()))
    }

    @Test
    fun epochAndTombstonesAreIndependent() {
        val guard = TranscriptWriteGuard()
        guard.tombstone(1L)
        val captured = guard.currentEpoch()
        guard.bumpEpoch()
        // Wrong epoch AND tombstoned: still rejected, no crash.
        assertFalse(guard.mayWrite(callId = 1L, capturedEpoch = captured))
        // Right epoch but tombstoned.
        assertFalse(guard.mayWrite(callId = 1L, capturedEpoch = guard.currentEpoch()))
    }
}
