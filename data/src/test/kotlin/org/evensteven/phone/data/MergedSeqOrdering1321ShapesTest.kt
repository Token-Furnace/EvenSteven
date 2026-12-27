package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1328 one-time renumber-by-wall-time rule, both device shapes folded in
 * as pure mirrors of the adapter's decision (marker threaded by hand):
 * first start renumbers every listed call by wall time, second start writes
 * nothing, cap-raise old listings renumber again by time (#1334 exception).
 *
 * S25 shape: 566 Android calls, misplaced block ids 88..320 (233 rows).
 * S20 shape: 328 Android calls, 128 misplaced beyond the newest 200.
 */
class MergedSeqOrdering1321ShapesTest {

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    /** One refresh publication exactly as the adapter performs it, marker threaded. */
    private fun refresh(
        marker: Boolean,
        existing: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        nowMs: Long,
    ): Pair<Map<MergedSeqKey, Long>, Boolean> {
        val seqs = MergedSeqOrdering.assign(existing, encounter.map { it.first })
        val newKeys = encounter.map { it.first }.filter { it !in existing.keys }.toSet()
        val walls = encounter
        val highWater = seqs.values.maxOrNull() ?: 0L
        val plan = when {
            !marker -> MergedSeqOrdering.renumberByWallTimePlan(seqs, walls, highWater)
            MergedSeqOrdering.hasOldArrival(newKeys, walls, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, walls, highWater)
            MergedSeqOrdering.hasMisplacedOldArrival(seqs, walls, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, walls, highWater)
            else -> emptyMap()
        }
        val after = seqs + plan
        return after to (marker || !marker)
    }

    private fun display(
        encounter: List<Pair<MergedSeqKey, Long>>,
        seqs: Map<MergedSeqKey, Long>,
    ): List<Pair<MergedSeqKey, Long>> = MergedSeqOrdering.sortByMergedSeq(
        encounter, seqs, { it.first }, { it.second },
    )

    private fun assertNewestFirst(shown: List<Pair<MergedSeqKey, Long>>) {
        val times = shown.map { it.second }
        for (i in 1..times.lastIndex) {
            assertTrue("row ${i - 1} newer than row $i", times[i - 1] >= times[i])
        }
    }

    private fun wrongDb(
        encounter: List<Pair<MergedSeqKey, Long>>,
        blockIds: LongRange,
        base: Long,
    ): Map<MergedSeqKey, Long> {
        val seqs = MergedSeqOrdering.assign(emptyMap(), encounter.map { it.first }).toMutableMap()
        encounter.filter { it.first.source == "cellular" && it.first.sourceId.toLong() in blockIds }
            .forEachIndexed { i, pair -> seqs[pair.first] = base + i }
        return seqs
    }

    private fun s25Encounter(): List<Pair<MergedSeqKey, Long>> {
        val today = 1_770_000_000_000L
        val cellular = (1L..566L).map { id ->
            val wall = when {
                id in 88..320 -> 1_758_000_000_000L + id * 10_000L
                id >= 321 -> today + id * 1_000L
                else -> 1_500_000_000_000L + id
            }
            key("cellular", id) to wall
        }
        val sip = (1L..300L).map { id -> key("sip", id) to today + 500_000L + id * 1_000L }
        val textsEra = (1L..510L).map { id ->
            val source = if (id % 2 == 0L) "carrier" else "voip"
            val wall = if (id <= 500) 1_450_000_000_000L + id * 1_000_000L else today + id
            key(source, id) to wall
        }
        return (sip + textsEra + cellular).sortedByDescending { it.second }
    }

    @Test
    fun s25ShapeOneTimeRepairWholeListNewestFirstSecondStartNothing() {
        val encounter = s25Encounter()
        val nowMs = 1_770_000_000_000L + 86_400_000L
        val wrong = wrongDb(encounter, 88L..320L, 10_000L)
        val (after, marker) = refresh(marker = false, wrong, encounter, nowMs)
        assertTrue("marker written", marker)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val cellular = shown.filter { it.first.source == "cellular" }
        val blockPos = cellular.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() in 88..320 }.map { it.first }
        val newerPos = cellular.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() >= 321 }.map { it.first }
        assertTrue("block below newer calls", blockPos.all { b -> newerPos.all { n -> n < b } })
        // Second start: marker set, no old arrival, nothing changes.
        val (again, _) = refresh(marker = true, after, encounter, nowMs)
        assertEquals(after, again)
    }

    private fun s20Encounter(): List<Pair<MergedSeqKey, Long>> {
        val today = 1_770_000_000_000L
        val cellular = (1L..328L).map { id ->
            val wall = if (id <= 128) 1_500_000_000_000L + id * 1_000_000L else today + id * 1_000L
            key("cellular", id) to wall
        }
        val sip = (1L..80L).map { id -> key("sip", id) to today + 400_000L + id * 1_000L }
        val textsEra = (1L..120L).map { id ->
            val source = if (id % 2 == 0L) "carrier" else "voip"
            key(source, id) to 1_450_000_000_000L + id * 1_000_000L
        }
        return (sip + textsEra + cellular).sortedByDescending { it.second }
    }

    @Test
    fun s20ShapeCapRaiseOldOnesRenumberByTimeAgain() {
        val encounter = s20Encounter()
        val nowMs = 1_770_000_000_000L + 86_400_000L
        val cellular = encounter.filter { it.first.source == "cellular" }
        val preKeys = cellular.sortedByDescending { it.second }.take(200).map { it.first }.toSet()
        val preEncounter = encounter.filter { it.first in preKeys || it.first.source != "cellular" }
        val (seeded, marker1) = refresh(marker = false, emptyMap(), preEncounter, nowMs)
        assertTrue(marker1)
        // Cap raised: the 128 older ones are new keys, months old -> exception.
        val (after, _) = refresh(marker = true, seeded, encounter, nowMs)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val shownIds = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((328L downTo 1L).toList(), shownIds)
    }
}
