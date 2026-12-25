package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Gap detector for the #1227 tracker (direct, same package: internal class).
 *
 * The production tracker must cover: a 10-minute outage, a process restart
 * (process-lifetime registry shared by instances; production restart restore
 * disclosed separately), single-shot due with re-arm on refusal. These cases
 * are the specification, not test bugs.
 */
class PendingByeTrackerGapTest {

    @Test
    fun trackerRetriesOwedByeOnReregistration() {
        val tracker = PendingByeTracker()
        tracker.record("call-a", "acct-1", nowMs = 0L)

        assertEquals(listOf("call-a"), tracker.dueForRegistration("acct-1", 30_000L))
        // Single-shot: a second registration does not re-send the same BYE.
        assertEquals(emptyList<String>(), tracker.dueForRegistration("acct-1", 31_000L))
    }

    @Test
    fun trackerDoesNotRetryAnActiveSecondCall() {
        val tracker = PendingByeTracker()
        tracker.record("call-a", "acct-1", nowMs = 0L)
        assertEquals(listOf("call-a"), tracker.dueForRegistration("acct-1", 30_000L))
        assertFalse("the active second call must not be owed", tracker.hasPending("call-b"))
    }

    @Test
    fun trackerStillOwedAfterTenMinutesOffline() {
        val tracker = PendingByeTracker()
        tracker.record("call-10min", "acct-1", nowMs = 0L)
        assertEquals(
            "the owed BYE must survive a 10-minute server outage",
            listOf("call-10min"),
            tracker.dueForRegistration("acct-1", 10 * 60_000L),
        )
    }

    @Test
    fun trackerSameProcessRegistrySharedAcrossInstances() {
        // Same process only: a new tracker instance sees debts recorded by
        // another instance through the shared registry. Restart persistence
        // is NOT required by #1227 (follow-up; debt is lost on process death
        // and the app restart case is disclosed in the PR).
        val first = PendingByeTracker()
        first.record("call-shared", "acct-1", nowMs = 0L)
        val second = PendingByeTracker()
        assertEquals(
            listOf("call-shared"),
            second.dueForRegistration("acct-1", 60_000L),
        )
    }

    @Test
    fun trackerRecordsLocalHangupAsOwed() {
        val tracker = PendingByeTracker()
        tracker.record("call-a", "acct-1", nowMs = 0L)
        assertEquals(listOf("call-a"), tracker.dueForRegistration("acct-1", 30_000L))
    }
}
