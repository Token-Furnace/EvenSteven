package org.evensteven.phone.lab

import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.data.MergedSeqOrdering

/**
 * #1321 debug aggregate: blinded counts only, read-only, for the Recents
 * merged ordering state. Never prints identifiers, keys, numbers or
 * timestamps - only counts and true/false flags, so a lab walk can check
 * ordering without touching personal data.
 *
 * Inputs are the rendered (seq DESC) row order, the wall clock per row, the
 * persisted `merged_call_seq` table and the phone clock NOW. All counting is
 * pure so it runs under JVM tests in [RecentsAggregateTest].
 */
object RecentsAggregate {

    data class Counts(
        val rows: Int,
        val keyed: Int,
        val keyless: Int,
        val sipRows: Int,
        val cellularRows: Int,
        val otherSourceRows: Int,
        val dupKeys: Int,
        val wallsOld: Int,
        val wallsRecent: Int,
        val seqTableRows: Int,
        val seqSip: Int,
        val seqCellular: Int,
        val seqOther: Int,
        val orphanSeq: Int,
        val orphanSip: Int,
        val orphanCellular: Int,
        val orphanOther: Int,
        val keyedWithoutSeq: Int,
        val sipWithoutSeq: Int,
        val cellularWithoutSeq: Int,
        val inversions: Int,
        val oldAboveRecent: Int,
        val oldOld: Int,
        val recentRecent: Int,
        val misplacedOldArrival: Boolean,
        val oldOldWithoutTrigger: Int,
        val publicationMoves: Int,
        val publicationLenDiff: Int,
        val wallMoves: Int,
    ) {
        /** One blinded `key=value` field list, counts and flags only. */
        fun fields(): String = listOf(
            "rows=$rows" to true,
            "keyed=$keyed" to true,
            "keyless=$keyless" to true,
            "sip_rows=$sipRows" to true,
            "cellular_rows=$cellularRows" to true,
            "other_source_rows=$otherSourceRows" to true,
            "dup_keys=$dupKeys" to true,
            "walls_old=$wallsOld" to true,
            "walls_recent=$wallsRecent" to true,
            "seq_table_rows=$seqTableRows" to true,
            "seq_sip=$seqSip" to true,
            "seq_cellular=$seqCellular" to true,
            "seq_other=$seqOther" to true,
            "orphan_seq=$orphanSeq" to true,
            "orphan_sip=$orphanSip" to true,
            "orphan_cellular=$orphanCellular" to true,
            "orphan_other=$orphanOther" to true,
            "keyed_without_seq=$keyedWithoutSeq" to true,
            "sip_without_seq=$sipWithoutSeq" to true,
            "cellular_without_seq=$cellularWithoutSeq" to true,
            "inversions=$inversions" to true,
            "old_above_recent=$oldAboveRecent" to true,
            "old_old=$oldOld" to true,
            "recent_recent=$recentRecent" to true,
            "misplaced_old_arrival=$misplacedOldArrival" to true,
            "old_old_without_trigger=$oldOldWithoutTrigger" to true,
            "publication_moves=$publicationMoves" to true,
            "publication_len_diff=$publicationLenDiff" to true,
            "wall_moves=$wallMoves" to true,
        ).joinToString(" ") { (kv, _) -> kv }
    }

    /** One rendered row: stable key when it has one, wall stamp, source kind. */
    data class Row(
        val key: MergedSeqKey?,
        val wall: Long,
        val source: String? = null,
    )

    fun compute(
        seqOrder: List<Row>,
        seqs: Map<MergedSeqKey, Long>,
        nowMs: Long,
        publicationKeys: List<MergedSeqKey?> = emptyList(),
    ): Counts {
        val cutoff = nowMs - MergedSeqOrdering.OLD_ARRIVAL_WINDOW_MS
        val keyed = seqOrder.filter { it.key != null }
        val keySet = keyed.mapNotNull { it.key }.toSet()

        val sipRows = seqOrder.count { it.source == MergedSeqOrdering.SOURCE_SIP_CALL }
        val cellularRows = seqOrder.count { it.source == MergedSeqOrdering.SOURCE_CELLULAR_CALL }
        val otherSourceRows = seqOrder.count { r ->
            r.key != null &&
                r.source != MergedSeqOrdering.SOURCE_SIP_CALL &&
                r.source != MergedSeqOrdering.SOURCE_CELLULAR_CALL
        }

        // Duplicated rendered stable keys (repeated rows break page joins).
        val seen = HashSet<MergedSeqKey>()
        var dupKeys = 0
        for (row in keyed) {
            val k = row.key!!
            if (!seen.add(k)) dupKeys++
        }

        var wallsOld = 0
        var wallsRecent = 0
        for (row in seqOrder) {
            if (row.wall < cutoff) wallsOld++ else wallsRecent++
        }

        val seqBySource = seqs.keys.groupBy { it.source }
        val seqSip = seqBySource[MergedSeqOrdering.SOURCE_SIP_CALL]?.size ?: 0
        val seqCellular = seqBySource[MergedSeqOrdering.SOURCE_CELLULAR_CALL]?.size ?: 0
        val seqOther = seqs.keys.count {
            it.source != MergedSeqOrdering.SOURCE_SIP_CALL &&
                it.source != MergedSeqOrdering.SOURCE_CELLULAR_CALL
        }

        val orphan = seqs.keys.filter { it !in keySet }
        val orphanSip = orphan.count { it.source == MergedSeqOrdering.SOURCE_SIP_CALL }
        val orphanCellular = orphan.count { it.source == MergedSeqOrdering.SOURCE_CELLULAR_CALL }
        val orphanOther = orphan.count {
            it.source != MergedSeqOrdering.SOURCE_SIP_CALL &&
                it.source != MergedSeqOrdering.SOURCE_CELLULAR_CALL
        }

        val withoutSeq = keyed.filter { seqs[it.key] == null }
        val sipWithoutSeq = withoutSeq.count { it.source == MergedSeqOrdering.SOURCE_SIP_CALL }
        val cellularWithoutSeq = withoutSeq.count { it.source == MergedSeqOrdering.SOURCE_CELLULAR_CALL }

        // Pair inversions on the rendered order vs wall DESC, classified by
        // old (>1d vs NOW) upper/lower. O(n log n) Fenwick count: for each
        // lower row j count earlier upper rows i<j with wall_i < wall_j,
        // split by the upper row's old/recent flag; !upperOld && lowerOld is
        // impossible (wall_i < wall_j with wall_i >= cutoff > wall_j), so the
        // three classes partition every inversion exactly as the pairwise
        // pass did.
        val wallsSortedUnique = seqOrder.map { it.wall }.distinct().sorted()
        val rankOf = wallsSortedUnique.withIndex().associate { it.value to it.index }
        val bitOld = IntArray(wallsSortedUnique.size + 1)
        val bitRecent = IntArray(wallsSortedUnique.size + 1)
        fun bitQuery(bit: IntArray, prefix: Int): Int {
            var sum = 0
            var i = prefix
            while (i > 0) { sum += bit[i]; i -= i and -i }
            return sum
        }
        fun bitAdd(bit: IntArray, idx: Int) {
            var i = idx + 1
            while (i < bit.size) { bit[i] += 1; i += i and -i }
        }
        var inversions = 0
        var oldAboveRecent = 0
        var oldOld = 0
        var recentRecent = 0
        for (j in seqOrder.indices) {
            val lower = seqOrder[j]
            val r = rankOf[lower.wall]!!
            val lowerOld = lower.wall < cutoff
            val earlierOldBelow = bitQuery(bitOld, r)
            val earlierRecentBelow = bitQuery(bitRecent, r)
            if (lowerOld) {
                oldOld += earlierOldBelow
                inversions += earlierOldBelow
            } else {
                oldAboveRecent += earlierOldBelow
                recentRecent += earlierRecentBelow
                inversions += earlierOldBelow + earlierRecentBelow
            }
            if (lowerOld) bitAdd(bitOld, r) else bitAdd(bitRecent, r)
        }

        val misplaced = MergedSeqOrdering.hasMisplacedOldArrival(
            seqs = seqs,
            encounter = keyed.mapNotNull { r -> r.key?.let { k -> k to r.wall } },
            nowMs = nowMs,
        )
        val oldOldWithoutTrigger = if (misplaced) 0 else oldOld

        // Rendered (publication) order vs the seq order we counted: elementwise
        // moves when lengths match, else the length difference itself.
        val publicationMoves: Int
        val publicationLenDiff: Int
        if (publicationKeys.size == seqOrder.size) {
            publicationLenDiff = 0
            var moves = 0
            for (i in seqOrder.indices) {
                if (publicationKeys[i] != seqOrder[i].key) moves++
            }
            publicationMoves = moves
        } else {
            publicationLenDiff = kotlin.math.abs(publicationKeys.size - seqOrder.size)
            publicationMoves = 0
        }

        // Seq order vs stable wall DESC order: elementwise moves by original
        // position (stable sort keeps equal walls in list order).
        val indexed = seqOrder.withIndex().toList()
        val wallOrderIdx = indexed.sortedByDescending { it.value.wall }
        var wallMoves = 0
        for (i in seqOrder.indices) {
            if (wallOrderIdx[i].index != i) wallMoves++
        }

        return Counts(
            rows = seqOrder.size,
            keyed = keyed.size,
            keyless = seqOrder.size - keyed.size,
            sipRows = sipRows,
            cellularRows = cellularRows,
            otherSourceRows = otherSourceRows,
            dupKeys = dupKeys,
            wallsOld = wallsOld,
            wallsRecent = wallsRecent,
            seqTableRows = seqs.size,
            seqSip = seqSip,
            seqCellular = seqCellular,
            seqOther = seqOther,
            orphanSeq = orphan.size,
            orphanSip = orphanSip,
            orphanCellular = orphanCellular,
            orphanOther = orphanOther,
            keyedWithoutSeq = withoutSeq.size,
            sipWithoutSeq = sipWithoutSeq,
            cellularWithoutSeq = cellularWithoutSeq,
            inversions = inversions,
            oldAboveRecent = oldAboveRecent,
            oldOld = oldOld,
            recentRecent = recentRecent,
            misplacedOldArrival = misplaced,
            oldOldWithoutTrigger = oldOldWithoutTrigger,
            publicationMoves = publicationMoves,
            publicationLenDiff = publicationLenDiff,
            wallMoves = wallMoves,
        )
    }
}
