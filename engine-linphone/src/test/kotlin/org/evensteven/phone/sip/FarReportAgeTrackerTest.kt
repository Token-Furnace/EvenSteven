package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #819: the block-carried-figure tracker is pure. */
class FarReportAgeTrackerTest {
    private var nowMs = 0L
    private val tracker = FarReportAgeTracker(nowMs = { nowMs })

    @Test
    fun firstSampleIsUnknownEvenWithNonzeroFigures() {
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        assertNull(tracker.observe("c2", listOf(5f, 9f)))
    }

    @Test
    fun unchangedTupleStaysUnknownUntilAChange() {
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        nowMs += 1_000
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        nowMs += 4_000
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
    }

    @Test
    fun tupleChangeStampsAndThenAges() {
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        nowMs += 1_000
        assertEquals(0L, tracker.observe("c1", listOf(3f, 2f)))
        nowMs += 500
        assertEquals(500L, tracker.observe("c1", listOf(3f, 2f)))
        nowMs += 2_000
        assertEquals(2_500L, tracker.observe("c1", listOf(3f, 2f)))
    }

    @Test
    fun anotherChangeRearmsTheAge() {
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        nowMs += 1_000
        assertEquals(0L, tracker.observe("c1", listOf(3f, 2f)))
        nowMs += 4_000
        assertEquals(0L, tracker.observe("c1", listOf(4f, 2f)))
        nowMs += 100
        assertEquals(100L, tracker.observe("c1", listOf(4f, 2f)))
    }

    @Test
    fun forgetStartsUnknownAgain() {
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        nowMs += 1_000
        assertEquals(0L, tracker.observe("c1", listOf(3f, 2f)))
        tracker.forget("c1")
        nowMs += 1_000
        assertNull(tracker.observe("c1", listOf(3f, 2f)))
        nowMs += 1_000
        assertEquals(0L, tracker.observe("c1", listOf(5f, 2f)))
    }

    @Test
    fun backwardsClockNeverYieldsNegativeAge() {
        assertNull(tracker.observe("c1", listOf(1f, 2f)))
        nowMs += 1_000
        assertEquals(0L, tracker.observe("c1", listOf(3f, 2f)))
        nowMs -= 500
        assertEquals(0L, tracker.observe("c1", listOf(3f, 2f)))
    }
}
