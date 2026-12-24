package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #819: the observation-based far-end RTCP report age tracker is pure. */
class FarReportAgeTrackerTest {
    private var nowMs = 0L
    private val tracker = FarReportAgeTracker(nowMs = { nowMs })

    @Test
    fun firstSampleWithFreshEvidenceAgesZero() {
        assertEquals(0L, tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f)))
    }

    @Test
    fun firstSampleWithoutEvidenceIsUnknown() {
        assertNull(tracker.observe("c1", freshEvidence = false, tuple = listOf(1f, 2f)))
    }

    @Test
    fun ageGrowsWithoutEvidence() {
        tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f))
        nowMs += 1_000
        assertEquals(1_000L, tracker.observe("c1", freshEvidence = false, tuple = listOf(1f, 2f)))
        nowMs += 4_000
        assertEquals(5_000L, tracker.observe("c1", freshEvidence = false, tuple = listOf(1f, 2f)))
    }

    @Test
    fun tupleChangeStampsWithoutFreshEvidence() {
        assertNull(tracker.observe("c1", freshEvidence = false, tuple = listOf(1f, 2f)))
        nowMs += 1_000
        assertEquals(0L, tracker.observe("c1", freshEvidence = false, tuple = listOf(3f, 2f)))
        nowMs += 500
        assertEquals(500L, tracker.observe("c1", freshEvidence = false, tuple = listOf(3f, 2f)))
    }

    @Test
    fun freshEvidenceStampsDespiteSameTuple() {
        tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f))
        nowMs += 3_000
        assertEquals(0L, tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f)))
    }

    @Test
    fun forgetStartsUnknownAgain() {
        tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f))
        tracker.forget("c1")
        nowMs += 1_000
        assertNull(tracker.observe("c1", freshEvidence = false, tuple = listOf(1f, 2f)))
        assertEquals(0L, tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f)))
    }

    @Test
    fun backwardsClockNeverYieldsNegativeAge() {
        tracker.observe("c1", freshEvidence = true, tuple = listOf(1f, 2f))
        nowMs -= 500
        assertEquals(0L, tracker.observe("c1", freshEvidence = false, tuple = listOf(1f, 2f)))
    }
}
