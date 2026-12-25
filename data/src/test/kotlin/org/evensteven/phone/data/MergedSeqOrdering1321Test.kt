package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1328 one-time renumber-by-wall-time rule, pure-function tests:
 * every listed call renumbers by wall time (newest first, tie source_id
 * descending), numbers above the highest seq ever used, untouched rows keep
 * their seqs; the #1334 old-arrival exception fires only for a new row more
 * than one day older than the phone clock NOW.
 */
class MergedSeqOrdering1321Test {

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    @Test
    fun planOrdersNewestWallFirstTieSourceIdDescending() {
        val today = 1_770_000_000_000L
        val encounter = listOf(
            key("cellular", 5L) to today,
            key("cellular", 9L) to today,      // same wall: higher source_id first
            key("sip", 2L) to today + 1_000L,  // newest wall first
            key("cellular", 1L) to today - 1_000L,
        )
        val seqs = encounter.associate { (k, _) -> k to 10L }
        val plan = MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter)
        val bySeq = plan.entries.sortedByDescending { it.value }.map { it.key }
        assertEquals(
            listOf(key("sip", 2L), key("cellular", 9L), key("cellular", 5L), key("cellular", 1L)),
            bySeq,
        )
    }

    @Test
    fun planNumbersStartAboveHighWaterAndStayDistinct() {
        val encounter = listOf(key("cellular", 1L) to 100L, key("sip", 2L) to 200L)
        val seqs = encounter.associate { (k, _) -> k to 5L }
        val highWater = 500L
        val plan = MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater)
        assertEquals(2, plan.size)
        plan.values.forEach { assertTrue("every number above the highest ever used", it > highWater) }
        assertEquals(plan.values.toSet().size, plan.size)
    }

    @Test
    fun planLeavesUntouchedRowsTheirSeqs() {
        val encounter = listOf(key("cellular", 1L) to 300L)
        val invisible = key("sip", 99L) to 7L
        val seqs = mapOf(key("cellular", 1L) to 5L, invisible.first to 7L)
        val plan = MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter)
        assertEquals(setOf(key("cellular", 1L)), plan.keys)
        assertEquals(7L, seqs[invisible.first])
    }

    @Test
    fun planEmptyWhenNothingListedHasSeqRow() {
        val encounter = listOf(key("cellular", 1L) to 300L)
        val plan = MergedSeqOrdering.renumberByWallTimePlan(emptyMap(), encounter)
        assertTrue(plan.isEmpty())
    }

    @Test
    fun oldArrivalFiresOnlyBeyondOneDayVsClockNow() {
        val nowMs = 1_770_000_000_000L
        val fresh = key("sip", 1L) to nowMs - 86_399_000L // 23h59m: just arrived
        val old = key("sip", 2L) to nowMs - 86_400_001L // one day + 1ms: did not
        val encounter = listOf(fresh, old)
        assertFalse(
            "within one day keeps arrival order",
            MergedSeqOrdering.hasOldArrival(setOf(fresh.first), encounter, nowMs),
        )
        assertTrue(
            "more than one day older than clock NOW did not just arrive",
            MergedSeqOrdering.hasOldArrival(setOf(old.first), encounter, nowMs),
        )
        assertFalse(MergedSeqOrdering.hasOldArrival(emptySet(), encounter, nowMs))
    }
}
