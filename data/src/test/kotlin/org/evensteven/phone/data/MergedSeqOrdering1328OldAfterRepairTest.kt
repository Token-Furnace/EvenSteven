package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1328/#1321 regression (S25 proof 2026-12-26): after the one-time repair
 * has already run, an OLD call (30 days ago) was added/listed later. Its key was
 * inserted (got a top AUTOINCREMENT seq) but renumber-by-wall-time did not follow,
 * so on the next refresh the key is no longer "new" and hasOldArrival(newKeys,...)
 * cannot catch it. The row must NOT stay at position 1; it must be ordered by its
 * date within its source.
 *
 * Compiles on both unfixed and fixed head: the self-heal check is invoked via
 * reflection so this test runs on unfixed head (method absent => returns false =>
 * reproduces the bug => FAILS) and PASSES with the fix.
 */
class MergedSeqOrdering1328OldAfterRepairTest {

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    @Test
    fun oldCallAddedAfterRepairIsPlacedByDateNotAtTop() {
        val nowMs = 1_770_000_000_000L
        val recent1 = key("cellular", 100L) to nowMs - 60_000L          // 1 min ago
        val recent2 = key("sip", 200L) to nowMs - 30_000L               // 30s ago
        val old30d = key("cellular", 999L) to nowMs - 30L * 86_400_000L // 30 days ago
        val encounter = listOf(recent2, recent1, old30d) // newest-first by wall

        // State after repair already ran: recent rows have correct seqs; the old
        // call was inserted earlier (separate tx) and got TOP AUTOINCREMENT seq but
        // renumber-by-wall-time did NOT follow. Key is now "known" (not new).
        val seqs = linkedMapOf(
            recent1.first to 19L,
            recent2.first to 20L,
            old30d.first to 21L, // wrongly on top
        )
        val existingKeys = seqs.keys
        val newKeys = encounter.map { it.first }.filter { it !in existingKeys }.toSet()
        assertTrue("bug precondition: old key is no longer new", newKeys.isEmpty())
        assertFalse(
            "bug precondition: hasOldArrival misses a known (not-new) key",
            MergedSeqOrdering.hasOldArrival(newKeys, encounter, nowMs),
        )

        // Adapter decision (marker already set). Self-heal invoked via reflection
        // so the test compiles on unfixed head (absent => false => bug reproduced).
        val repaired = true
        val highWater = seqs.values.maxOrNull() ?: 0L
        val plan = when {
            !repaired -> MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater)
            MergedSeqOrdering.hasOldArrival(newKeys, encounter, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounter, highWater)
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
