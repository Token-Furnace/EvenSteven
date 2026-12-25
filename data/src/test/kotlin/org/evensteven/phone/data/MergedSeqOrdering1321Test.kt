package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1321 merged-call-seq regression tests, planner order:
 * within one source seq rises with source_id; a broken table (old calls
 * listed for the first time past the raised cap, or an already wrong
 * database) renumbers once in ONE transaction per source by source_id,
 * sources merged by time with a never-backwards per-source time.
 */
class MergedSeqOrdering1321Test {

    private fun key(source: String, id: Long) = MergedSeqKey(source, id.toString())

    /** One refresh publication exactly as the SQLite adapter performs it. */
    private fun refresh(
        existing: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
    ): Map<MergedSeqKey, Long> {
        // Adapter: newly seen pairs insert in reverse-encounter (tail-first)
        // order, AUTOINCREMENT hands out seqs, known pairs never update.
        val seqs = MergedSeqOrdering.assign(existing, encounter.map { it.first })
        val newKeys = encounter.map { it.first }.filter { it !in existing.keys }.toSet()
        val repair = MergedSeqOrdering.mergedCallSeqRepair(seqs, encounter, newKeys)
        if (repair.isEmpty()) return seqs
        return seqs + repair
    }

    private fun display(
        encounter: List<Pair<MergedSeqKey, Long>>,
        seqs: Map<MergedSeqKey, Long>,
    ): List<MergedSeqKey> = MergedSeqOrdering.sortByMergedSeq(
        encounter, seqs, { it.first }, { it.second },
    ).map { it.first }

    // ------------------------------------------------------------------
    // 1. FAILING case: cap raise lists old Android calls for the first time
    // ------------------------------------------------------------------

    @Test
    fun capRaiseOldAndroidCallsComeLastTodayCallsStayFirst() {
        // 328 Android calls: ids 1..128 are old (2024..2025), 129..328 today.
        val cellular = (1L..328L).map { id ->
            val wall = if (id <= 128) 1_500_000_000_000L + id else 1_700_999_000_000L + id
            key("cellular", id) to wall
        }
        // Some SIP calls today, listed before the cellular block in encounter.
        val sipToday = listOf(
            key("sip", 41L) to 1_700_999_999_000L,
            key("sip", 40L) to 1_700_999_998_000L,
        )
        // First publication with the old cap: only the newest 200 Android calls,
        // read newest-first exactly as the repository does.
        val cap200 = cellular.takeLast(200).reversed()
        var existing = emptyMap<MergedSeqKey, Long>()
        existing = refresh(existing, sipToday + cap200)

        // The limit is raised: the whole Android log is listed, the 128 older
        // ones are new keys for the first time.
        val raised = cellular.reversed()
        val after = refresh(existing, sipToday + raised)
        val order = display(sipToday + raised, after)

        // The 128 older ones come LAST; today's calls stay first.
        val oldBlock = order.takeLast(128)
        assertEquals((128L downTo 1L).map { key("cellular", it) }, oldBlock)
        val today = order.dropLast(128)
        assertEquals(sipToday.map { it.first } + (328L downTo 129L).map { key("cellular", it) }, today)
    }

    // ------------------------------------------------------------------
    // 2. Already wrong database repairs itself on refresh
    // ------------------------------------------------------------------

    @Test
    fun wrongDatabaseRepairsItselfOnRefresh() {
        val encounter = listOf(
            key("sip", 2L) to 1_700_999_000L,
            key("sip", 1L) to 1_700_888_000L,
            key("cellular", 7L) to 1_700_777_000L,
            key("cellular", 3L) to 1_700_666_000L,
        )
        // Seeded wrong numbers: cellular seqs reversed within the source.
        val wrong = mapOf(
            key("sip", 1L) to 10L,
            key("sip", 2L) to 40L,
            key("cellular", 3L) to 90L,
            key("cellular", 7L) to 20L,
        )
        val after = refresh(wrong, encounter)
        val order = display(encounter, after)
        // Within one source seq rises with source_id: cellular 7 above 3,
        // sip 2 above 1; sources merged by time.
        assertEquals(
            listOf(key("sip", 2L), key("sip", 1L), key("cellular", 7L), key("cellular", 3L)),
            order,
        )
    }

    // ------------------------------------------------------------------
    // 3. Renumber idempotent: second run changes nothing
    // ------------------------------------------------------------------

    @Test
    fun renumberSecondRunChangesNothing() {
        val encounter = listOf(
            key("sip", 2L) to 1_700_999_000L,
            key("sip", 1L) to 1_700_888_000L,
            key("cellular", 7L) to 1_700_777_000L,
        )
        val wrong = mapOf(
            key("sip", 1L) to 50L,
            key("sip", 2L) to 10L,
            key("cellular", 7L) to 99L,
        )
        val first = refresh(wrong, encounter)
        val keys = encounter.map { it.first }.toSet()
        val before = first.filterKeys { it in keys }
        val second = refresh(first, encounter)
        val after = second.filterKeys { it in keys }
        assertEquals(before, after)
        assertEquals(
            listOf(key("sip", 2L), key("sip", 1L), key("cellular", 7L)),
            display(encounter, after),
        )
    }
}
