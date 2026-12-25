package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1321 addendum: BOTH device shapes folded into the tests-first order
 * (failing test, repairs-itself, second-run idempotent, #609 unchanged).
 *
 * S25 shape (issue comment 2026-12-25 10:39 UTC): 566 Android calls with a
 * misplaced block of 233 rows (ids 88..320, back to October last year, row
 * 321 newer below), list over 1375 rows mixed SIP and texts-era rows.
 *
 * S20 shape (issue): 328 Android calls with 128 misplaced beyond the newest
 * 200, each mixed with SIP and texts-era rows.
 *
 * PASS after update: whole list newest first, same number of rows as before,
 * second start changes nothing.
 */
class MergedSeqOrdering1321ShapesTest {

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    /** One refresh publication exactly as the SQLite adapter performs it. */
    private fun refresh(
        existing: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
    ): Map<MergedSeqKey, Long> {
        val seqs = MergedSeqOrdering.assign(existing, encounter.map { it.first })
        val newKeys = encounter.map { it.first }.filter { it !in existing.keys }.toSet()
        val repair = MergedSeqOrdering.mergedCallSeqRepair(seqs, encounter, newKeys)
        if (repair.isEmpty()) return seqs
        return seqs + repair
    }

    private fun display(
        encounter: List<Pair<MergedSeqKey, Long>>,
        seqs: Map<MergedSeqKey, Long>,
    ): List<Pair<MergedSeqKey, Long>> = MergedSeqOrdering.sortByMergedSeq(
        encounter, seqs, { it.first }, { it.second },
    )

    /** Whole list newest first: no row sits below an older row above it. */
    private fun assertNewestFirst(shown: List<Pair<MergedSeqKey, Long>>) {
        val times = shown.map { it.second }
        for (i in 1..times.lastIndex) {
            assertTrue(
                "row ${i - 1} (${shown[i - 1].first}) is newer than row $i (${shown[i].first})",
                times[i - 1] >= times[i],
            )
        }
    }

    private fun healthy(encounter: List<Pair<MergedSeqKey, Long>>): Map<MergedSeqKey, Long> =
        refresh(emptyMap(), encounter)

    /** Saved wrong numbers of an updated phone: the misplaced block carries
     * the highest seqs (tail-first AUTOINCREMENT at the cap raise) above the
     * newer rows below it. */
    private fun wrongDb(
        encounter: List<Pair<MergedSeqKey, Long>>,
        blockIds: LongRange,
        base: Long,
    ): Map<MergedSeqKey, Long> {
        val seqs = healthy(encounter).toMutableMap()
        encounter.filter { it.first.source == "cellular" && it.first.sourceId.toLong() in blockIds }
            .forEachIndexed { i, pair -> seqs[pair.first] = base + i }
        return seqs
    }

    // ------------------------------------------------------------------
    // S25 shape: 566 Android calls, misplaced block ids 88..320 (233 rows)
    // ------------------------------------------------------------------

    private fun s25Encounter(): List<Pair<MergedSeqKey, Long>> {
        val today = 1_770_000_000_000L
        val cellular = (1L..566L).map { id ->
            val wall = when {
                id in 88..320 -> 1_758_000_000_000L + id * 10_000L // back to October last year
                id >= 321 -> today + id * 1_000L // today, id 321 newer below the block
                else -> 1_500_000_000_000L + id // already-listed old rows
            }
            key("cellular", id) to wall
        }
        // SIP calls today, id ascending = date ascending.
        val sip = (1L..300L).map { id -> key("sip", id) to today + 500_000L + id * 1_000L }
        // texts-era rows: old carrier/voip conversations back to the texts
        // era plus a few today; id ascending = date ascending.
        val textsEra = (1L..510L).map { id ->
            val source = if (id % 2 == 0L) "carrier" else "voip"
            val wall = if (id <= 500) 1_450_000_000_000L + id * 1_000_000L else today + id
            key(source, id) to wall
        }
        return (sip + textsEra + cellular).sortedByDescending { it.second }
    }

    @Test
    fun s25ShapeCapRaiseFailingTestWholeListNewestFirst() {
        val encounter = s25Encounter()
        val cellular = encounter.filter { it.first.source == "cellular" }
        // Before the cap raise only the newest 200 Android calls were listed.
        val preKeys = cellular.sortedByDescending { it.second }.take(200).map { it.first }.toSet()
        val preEncounter = encounter.filter { it.first in preKeys || it.first.source != "cellular" }
        val existing = refresh(emptyMap(), preEncounter)
        // Cap raised: the whole Android log is listed, the 233-row block
        // (ids 88..320) among the never-listed old calls.
        val after = refresh(existing, encounter)
        val shown = display(encounter, after)
        // Same number of rows as before the update: nothing lost, doubled.
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertEquals(encounter.map { it.first }.distinct().size, shown.size)
        // Whole list newest first.
        assertNewestFirst(shown)
        // The misplaced block sits below every newer Android call: row 321
        // newer below the block before the fix must rank above it after.
        val block = cellular.filter { it.first.sourceId.toLong() in 88..320 }
        val newer = cellular.filter { it.first.sourceId.toLong() >= 321 }
        val blockPos = block.map { pair -> shown.indexOfFirst { it.first == pair.first } }
        newer.forEach { pair ->
            val at = shown.indexOfFirst { it.first == pair.first }
            assertTrue("newer ${pair.first} must rank above the block", blockPos.all { at < it })
        }
    }

    @Test
    fun s25ShapeWrongDatabaseRepairsItself() {
        val encounter = s25Encounter()
        val wrong = wrongDb(encounter, 88L..320L, 10_000L)
        val after = refresh(wrong, encounter)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val cellular = shown.filter { it.first.source == "cellular" }
        val blockPos = cellular.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() in 88..320 }.map { it.first }
        val newerPos = cellular.mapIndexed { i, p -> i to p }
            .filter { it.second.first.sourceId.toLong() >= 321 }.map { it.first }
        assertTrue("block below newer calls", blockPos.all { b -> newerPos.all { n -> n < b } })
    }

    @Test
    fun s25ShapeSecondStartChangesNothing() {
        val encounter = s25Encounter()
        val wrong = wrongDb(encounter, 88L..320L, 20_000L)
        val first = refresh(wrong, encounter)
        // Second start: same publication again, nothing changes.
        val second = refresh(first, encounter)
        assertEquals(first, second)
        val shown = display(encounter, second)
        assertNewestFirst(shown)
    }

    // ------------------------------------------------------------------
    // S20 shape: 328 Android calls, 128 misplaced beyond the newest 200
    // ------------------------------------------------------------------

    private fun s20Encounter(): List<Pair<MergedSeqKey, Long>> {
        val today = 1_770_000_000_000L
        // 328 Android calls: ids 1..128 old (22 May 2025 back to 26 Jan 2024),
        // ids 129..328 today; id ascending = date ascending, newest id 328.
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
    fun s20ShapeCapRaiseFailingTestOldOnesComeLast() {
        val encounter = s20Encounter()
        val cellular = encounter.filter { it.first.source == "cellular" }
        val preKeys = cellular.sortedByDescending { it.second }.take(200).map { it.first }.toSet()
        val preEncounter = encounter.filter { it.first in preKeys || it.first.source != "cellular" }
        val existing = refresh(emptyMap(), preEncounter)
        val after = refresh(existing, encounter)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        // The 128 older ones come LAST in date order; today's calls stay first.
        val shownIds = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((328L downTo 1L).toList(), shownIds)
    }

    @Test
    fun s20ShapeWrongDatabaseRepairsItself() {
        val encounter = s20Encounter()
        val wrong = wrongDb(encounter, 1L..128L, 30_000L)
        val after = refresh(wrong, encounter)
        val shown = display(encounter, after)
        assertEquals(encounter.map { it.first }.toSet(), shown.map { it.first }.toSet())
        assertNewestFirst(shown)
        val shownIds = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((328L downTo 1L).toList(), shownIds)
    }

    @Test
    fun s20ShapeSecondStartChangesNothing() {
        val encounter = s20Encounter()
        val wrong = wrongDb(encounter, 1L..128L, 40_000L)
        val first = refresh(wrong, encounter)
        val second = refresh(first, encounter)
        assertEquals(first, second)
        val shown = display(encounter, second)
        assertNewestFirst(shown)
        val shownIds = shown.filter { it.first.source == "cellular" }.map { it.first.sourceId.toLong() }
        assertEquals((328L downTo 1L).toList(), shownIds)
    }
}
