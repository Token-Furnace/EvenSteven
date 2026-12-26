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

    /**
     * #1328/#1321 regression (S25 proof 2026-12-26): after the one-time repair
     * has already run, an OLD call (30 days ago) is added/listed later. Its key
     * was inserted (got a top AUTOINCREMENT seq) but the renumber-by-wall-time did
     * not follow, so on the next refresh the key is no longer "new" and the
     * hasOldArrival(newKeys,...) gate cannot catch it. The row must NOT stay at
     * position 1; it must be ordered by its date within its source.
     *
     * Mirrors the adapter decision with marker=true (repair already done).
     */
    @Test
    fun oldCallAddedAfterRepairIsPlacedByDateNotAtTop() {
        val nowMs = 1_770_000_000_000L
        val recent1 = key("cellular", 100L) to nowMs - 60_000L          // 1 min ago
        val recent2 = key("sip", 200L) to nowMs - 30_000L               // 30s ago
        val old30d = key("cellular", 999L) to nowMs - 30L * 86_400_000L // 30 days ago
        // Encounter is newest-first by wall (as the repository lists).
        val encounter = listOf(recent2, recent1, old30d)

        // State after repair already ran: recent rows have correct seqs; the old
        // call was inserted earlier (separate tx) and got TOP AUTOINCREMENT seq but
        // renumber-by-wall-time did NOT follow. Key is now "known" (not new).
        val seqs = linkedMapOf(
            recent1.first to 19L,
            recent2.first to 20L,
            old30d.first to 21L, // wrongly on top (inserted last, never renumbered)
        )
        val existingKeys = seqs.keys
        val newKeys = encounter.map { it.first }.filter { it !in existingKeys }.toSet()
        assertTrue("the old key is no longer new (this is the bug precondition)", newKeys.isEmpty())

        // Adapter decision as on head: marker already set.
        val repaired = true
        val highWater = seqs.values.maxOrNull() ?: 0L
        val plan = when {
            !repaired -> MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater)
            MergedSeqOrdering.hasOldArrival(newKeys, encounter, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater)
            // #1328/#1321 self-heal (present on fixed code): detect old row that was
            // inserted but never renumbered (no longer "new"). Reflection keeps this
            // test compilable on unfixed head where the method does not exist.
            misplacedOldArrivalCompat(seqs, encounter, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater)
            else -> emptyMap()
        }
        val after = seqs + plan
        val shown = MergedSeqOrdering.sortByMergedSeq(encounter, after, { it.first }, { it.second })
            .map { it.first }

        assertEquals(
            "old 30-day call added after repair must be ordered by date, not at position 1",
            listOf(recent2.first, recent1.first, old30d.first),
            shown,
        )
    }

    /**
     * Calls MergedSeqOrdering.hasMisplacedOldArrival when present (fixed code).
     * Returns false on unfixed head where the method does not exist, so the test
     * compiles and FAILS on head (reproducing the bug) and PASSES with the fix.
     */
    private fun misplacedOldArrivalCompat(
        seqs: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        nowMs: Long,
    ): Boolean {
        return runCatching {
            val m = MergedSeqOrdering::class.java.getMethod(
                "hasMisplacedOldArrival",
                Map::class.java,
                List::class.java,
                Long::class.javaPrimitiveType,
            )
            m.invoke(MergedSeqOrdering, seqs, encounter, nowMs) as Boolean
        }.getOrDefault(false)
    }
}
