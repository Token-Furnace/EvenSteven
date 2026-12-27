package org.evensteven.phone.lab

import org.evensteven.phone.data.MergedSeqKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentsAggregateTest {

    private val nowMs = 1_700_000_000_000L
    private val sip = { id: String -> MergedSeqKey("sip", id) }
    private val cellular = { id: String -> MergedSeqKey("cellular", id) }
    private val hour = 3_600_000L
    private val day = 86_400_000L

    private fun row(key: MergedSeqKey?, wall: Long, source: String? = null) =
        RecentsAggregate.Row(key = key, wall = wall, source = source)

    @Test
    fun `healthy newest-first order reports zero inversions and no trigger`() {
        val seqOrder = listOf(
            row(sip("10"), nowMs - hour, "sip"),
            row(cellular("5"), nowMs - 2 * hour, "cellular"),
            row(sip("9"), nowMs - 3 * hour, "sip"),
            row(cellular("4"), nowMs - 4 * hour, "cellular"),
        )
        val seqs = mapOf(
            sip("10") to 40L, cellular("5") to 39L, sip("9") to 38L, cellular("4") to 37L,
        )
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(4, counts.rows)
        assertEquals(0, counts.inversions)
        assertEquals(0, counts.oldAboveRecent)
        assertEquals(0, counts.oldOld)
        assertEquals(0, counts.recentRecent)
        assertFalse(counts.misplacedOldArrival)
        assertEquals(0, counts.oldOldWithoutTrigger)
        assertEquals(0, counts.wallMoves)
        assertEquals(0, counts.publicationMoves)
        assertEquals(0, counts.keyedWithoutSeq)
        assertEquals(0, counts.orphanSeq)
        assertEquals(0, counts.dupKeys)
    }

    @Test
    fun `old above recent inversion is counted apart from old-old inversions`() {
        // An old call sits above a recent one (the #1321 misplaced block shape).
        val seqOrder = listOf(
            row(sip("old1"), nowMs - 3 * day, "sip"),
            row(cellular("rec1"), nowMs - hour, "cellular"),
            row(sip("old2"), nowMs - 5 * day, "sip"),
        )
        val seqs = mapOf(sip("old1") to 90L, cellular("rec1") to 50L, sip("old2") to 89L)
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        // pairs: (old1 above rec1) inversion old-above-recent 1; (old1 above old2)
        // old1 wall newer than old2 -> correct, not inversion; (rec1 above old2)
        // rec1 newer -> correct.
        assertEquals(1, counts.inversions)
        assertEquals(1, counts.oldAboveRecent)
        assertEquals(0, counts.oldOld)
        assertEquals(0, counts.recentRecent)
        assertTrue(counts.misplacedOldArrival)
        assertEquals(0, counts.oldOldWithoutTrigger)
    }

    @Test
    fun `old-old inversion after repair has no trigger and is reported separately`() {
        // Post-repair residual #1321 gap: recents correct on top, old rows below,
        // but among the old rows a newer-old sits below an older-old.
        val recent = row(cellular("rec1"), nowMs - hour, "cellular")
        val olderOld = row(sip("oldA"), nowMs - 6 * day, "sip")
        val newerOld = row(sip("oldB"), nowMs - 4 * day, "sip")
        val seqOrder = listOf(recent, olderOld, newerOld)
        val seqs = mapOf(
            cellular("rec1") to 100L,
            sip("oldA") to 80L,
            sip("oldB") to 79L,
        )
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(1, counts.inversions) // olderOld above newerOld
        assertEquals(0, counts.oldAboveRecent)
        assertEquals(1, counts.oldOld)
        assertEquals(0, counts.recentRecent)
        assertFalse(counts.misplacedOldArrival) // maxOldSeq 80 < minRecentSeq 100
        assertEquals(1, counts.oldOldWithoutTrigger)
        assertTrue(counts.fields().contains("old_old_without_trigger=1"))
    }

    @Test
    fun `recent-recent inversions counted separately clock-jump shape`() {
        val seqOrder = listOf(
            row(sip("a"), nowMs - 2 * hour, "sip"),
            row(sip("b"), nowMs - hour, "sip"),
        )
        val seqs = mapOf(sip("a") to 6L, sip("b") to 5L)
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(1, counts.inversions)
        assertEquals(0, counts.oldAboveRecent)
        assertEquals(0, counts.oldOld)
        assertEquals(1, counts.recentRecent)
    }

    @Test
    fun `orphan seq rows and keyless rows counted blinded`() {
        val seqOrder = listOf(
            row(null, nowMs - hour),
            row(sip("1"), nowMs - 2 * hour, "sip"),
        )
        val seqs = mapOf(
            sip("1") to 7L,
            sip("ghost") to 99L,
            cellular("gone") to 98L,
            MergedSeqKey("voip", "c") to 97L,
        )
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(2, counts.rows)
        assertEquals(1, counts.keyless)
        assertEquals(3, counts.orphanSeq)
        assertEquals(1, counts.orphanSip)
        assertEquals(1, counts.orphanCellular)
        assertEquals(1, counts.orphanOther)
        assertEquals(0, counts.keyedWithoutSeq)
        assertEquals(4, counts.seqTableRows)
        assertEquals(2, counts.seqSip)
        assertEquals(1, counts.seqCellular)
        assertEquals(1, counts.seqOther)
    }

    @Test
    fun `visible stable keys without seq counted as unmatched`() {
        val seqOrder = listOf(
            row(sip("1"), nowMs - hour, "sip"),
            row(cellular("2"), nowMs - 2 * hour, "cellular"),
        )
        val counts = RecentsAggregate.compute(seqOrder, emptyMap(), nowMs)
        assertEquals(2, counts.keyedWithoutSeq)
        assertEquals(1, counts.sipWithoutSeq)
        assertEquals(1, counts.cellularWithoutSeq)
        // no seqs at all: every key renders at Long.MIN_VALUE, wall tiebreak
        // keeps the given newest-first order, so no inversions
        assertEquals(0, counts.inversions)
        assertEquals(0, counts.seqTableRows)
    }

    @Test
    fun `duplicated rendered stable keys counted`() {
        val seqOrder = listOf(
            row(sip("1"), nowMs - hour, "sip"),
            row(sip("1"), nowMs - 2 * hour, "sip"),
        )
        val seqs = mapOf(sip("1") to 1L)
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(1, counts.dupKeys)
        assertEquals(2, counts.sipRows)
    }

    @Test
    fun `publication order drift counted elementwise`() {
        val seqOrder = listOf(
            row(sip("1"), nowMs - hour, "sip"),
            row(sip("2"), nowMs - 2 * hour, "sip"),
        )
        val seqs = mapOf(sip("1") to 2L, sip("2") to 1L)
        val same = listOf<MergedSeqKey?>(sip("1"), sip("2"))
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs, same)
        assertEquals(0, counts.publicationMoves)
        val swapped = listOf<MergedSeqKey?>(sip("2"), sip("1"))
        val swappedCounts = RecentsAggregate.compute(seqOrder, seqs, nowMs, swapped)
        assertEquals(2, swappedCounts.publicationMoves)
        val short = listOf<MergedSeqKey?>(sip("1"))
        val shortCounts = RecentsAggregate.compute(seqOrder, seqs, nowMs, short)
        assertEquals(1, shortCounts.publicationLenDiff)
        assertEquals(0, shortCounts.publicationMoves)
    }

    @Test
    fun `wall order moves counted against stable wall desc`() {
        val seqOrder = listOf(
            row(sip("a"), nowMs - 3 * hour, "sip"),
            row(sip("b"), nowMs - hour, "sip"),
        )
        val seqs = mapOf(sip("a") to 1L, sip("b") to 2L)
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(2, counts.wallMoves)
        assertEquals(1, counts.inversions)
    }

    @Test
    fun `sip and cellular totals blinded per source`() {
        val seqOrder = listOf(
            row(sip("1"), nowMs - hour, "sip"),
            row(cellular("2"), nowMs - 2 * hour, "cellular"),
            row(MergedSeqKey("voip", "x"), nowMs - 3 * hour, "voip"),
        )
        val seqs = mapOf(sip("1") to 3L, cellular("2") to 2L, MergedSeqKey("voip", "x") to 1L)
        val counts = RecentsAggregate.compute(seqOrder, seqs, nowMs)
        assertEquals(1, counts.sipRows)
        assertEquals(1, counts.cellularRows)
        assertEquals(1, counts.otherSourceRows)
        assertEquals(1, counts.seqSip)
        assertEquals(1, counts.seqCellular)
        assertEquals(1, counts.seqOther)
    }
}
