package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingByeTrackerTest {

    @Test
    fun `registration before deadline makes the owed BYE due exactly once discharge`() {
        val tracker = PendingByeTracker()
        tracker.record("call-1", "acct-1", nowMs = 1_000)

        assertEquals(listOf("call-1"), tracker.dueForRegistration("acct-1", nowMs = 2_000))
        // single-shot: second registration does not re-send the same BYE.
        assertEquals(emptyList<String>(), tracker.dueForRegistration("acct-1", nowMs = 3_000))
        assertFalse(tracker.hasPending("call-1"))
        tracker.confirmDone("call-1")
    }

    @Test
    fun `registration for another account does not flush the debt`() {
        val tracker = PendingByeTracker()
        tracker.record("call-1", "acct-1", nowMs = 0)

        assertEquals(emptyList<String>(), tracker.dueForRegistration("acct-2", nowMs = 1_000))
        assertTrue(tracker.hasPending("call-1"))
    }

    @Test
    fun `past deadline expires without a retry`() {
        val tracker = PendingByeTracker()
        tracker.record("call-1", "acct-1", nowMs = 0)

        assertFalse(tracker.pastDeadline("call-1", PendingByeTracker.WINDOW_MS))
        assertTrue(tracker.pastDeadline("call-1", PendingByeTracker.WINDOW_MS + 1))
        assertEquals(listOf("call-1"), tracker.allPending())
    }

    @Test
    fun `registration exactly at deadline is still due`() {
        val tracker = PendingByeTracker()
        tracker.record("call-1", "acct-1", nowMs = 5_000)

        assertEquals(
            listOf("call-1"),
            tracker.dueForRegistration("acct-1", nowMs = 5_000 + PendingByeTracker.WINDOW_MS),
        )
    }

    @Test
    fun `blank ids are ignored and re-record refreshes the deadline`() {
        val tracker = PendingByeTracker()
        tracker.record("", "acct-1", nowMs = 0)
        tracker.record("call-1", "", nowMs = 0)
        assertFalse(tracker.hasPending("call-1"))

        tracker.record("call-1", "acct-1", nowMs = 0)
        tracker.record("call-1", "acct-1", nowMs = PendingByeTracker.WINDOW_MS)
        assertEquals(listOf("call-1"), tracker.dueForRegistration("acct-1", nowMs = PendingByeTracker.WINDOW_MS + 1))
        assertFalse(tracker.hasPending("call-1"))
    }

    @Test
    fun `refused retry re-arms the debt until accepted bounded failures`() {
        val tracker = PendingByeTracker()
        tracker.record("call-1", "acct-1", nowMs = 0)

        assertEquals(listOf("call-1"), tracker.dueForRegistration("acct-1", nowMs = 1_000))
        assertTrue(tracker.deferRetry("call-1", nowMs = 1_000))
        assertEquals(1, tracker.failureCount("call-1"))
        // re-armed: next registration transition retries.
        assertEquals(listOf("call-1"), tracker.dueForRegistration("acct-1", nowMs = 2_000))
        tracker.confirmDone("call-1")
        assertFalse(tracker.deferRetry("call-1", nowMs = 3_000))
        assertEquals(0, tracker.failureCount("call-1"))
    }

    @Test
    fun `expiry extension bounded by attempts`() {
        val tracker = PendingByeTracker()
        tracker.record("call-1", "acct-1", nowMs = 0)
        assertTrue(tracker.extendDeadline("call-1", PendingByeTracker.WINDOW_MS + 5_000))
        assertEquals(PendingByeTracker.WINDOW_MS + 5_000, tracker.deadlineOf("call-1"))
        assertFalse(tracker.pastDeadline("call-1", PendingByeTracker.WINDOW_MS + 5_000))
        assertTrue(tracker.pastDeadline("call-1", PendingByeTracker.WINDOW_MS + 5_000 + 1))
        tracker.confirmDone("call-1")
        assertFalse(tracker.extendDeadline("call-1", 6_000))
    }
}
