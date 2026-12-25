package org.evensteven.phone.data

import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport

/** One stream row identity (#609); text id shared by both seq tables. */
data class MergedSeqKey(val source: String, val sourceId: String)

/**
 * #609 merged ordering: per-store insert keys are incomparable across
 * streams, so merged display sorts by a persisted unified seq (seq DESC,
 * wall tiebreak) instead of wall time. New keys assign tail-first over
 * encounter order (SIP/VoIP block, then cellular/carrier, each
 * newest-first) so seq DESC reproduces it; known keys keep their seq.
 */
object MergedSeqOrdering {

    const val SOURCE_SIP_CALL = "sip"
    const val SOURCE_CELLULAR_CALL = "cellular"
    const val SOURCE_VOIP_CONVERSATION = "voip"
    const val SOURCE_CARRIER_CONVERSATION = "carrier"

    /** Above this many seq rows, publications prune non-visible keys. */
    const val PRUNE_THRESHOLD = 5000

    fun callKey(record: UnifiedCallRecord): MergedSeqKey? = when {
        record.localDbId != null -> MergedSeqKey(SOURCE_SIP_CALL, record.localDbId.toString())
        record.systemCallLogId != null ->
            MergedSeqKey(SOURCE_CELLULAR_CALL, record.systemCallLogId.toString())
        else -> null
    }

    /** Identity = last message (changed last message bubbles up); stub fallback: thread key. */
    fun conversationKey(conversation: VoipConversation): MergedSeqKey {
        val source = if (conversation.transport == VoipMessageTransport.CARRIER_SMS) {
            SOURCE_CARRIER_CONVERSATION
        } else {
            SOURCE_VOIP_CONVERSATION
        }
        return MergedSeqKey(source, conversation.lastMessageId ?: conversation.threadKey)
    }

    /** Blocked-folder pseudo-conversation: keyed by its latest blocked message. */
    fun blockedFolderKey(lastBlockedMessageId: String): MergedSeqKey =
        MergedSeqKey(SOURCE_CARRIER_CONVERSATION, lastBlockedMessageId)

    /** Newly seen keys in assignment order: reverse encounter, de-duplicated. */
    fun newKeysInAssignOrder(
        existing: Set<MergedSeqKey>,
        encounterOrder: List<MergedSeqKey>,
    ): List<MergedSeqKey> {
        val seen = HashSet<MergedSeqKey>()
        return encounterOrder.asReversed().filter { it !in existing && seen.add(it) }
    }

    /** Pure AUTOINCREMENT simulation; adapters read seqs back from SQLite. */
    fun assign(
        existing: Map<MergedSeqKey, Long>,
        encounterOrder: List<MergedSeqKey>,
    ): Map<MergedSeqKey, Long> {
        var next = existing.values.maxOrNull() ?: 0L
        val assigned = LinkedHashMap(existing)
        for (key in newKeysInAssignOrder(existing.keys, encounterOrder)) {
            assigned[key] = ++next
        }
        return assigned
    }

    fun shouldPrune(seqRowCount: Int): Boolean = seqRowCount > PRUNE_THRESHOLD

    /** Visible-set prune, applied only past [PRUNE_THRESHOLD]. */
    fun prune(
        existing: Map<MergedSeqKey, Long>,
        visible: Set<MergedSeqKey>,
    ): Map<MergedSeqKey, Long> =
        if (!shouldPrune(existing.size)) existing else existing.filterKeys { it in visible }

    /** Seq DESC primary, wall DESC tiebreak; no seq sinks to wall-only. */
    fun <T> sortByMergedSeq(
        items: List<T>,
        seq: Map<MergedSeqKey, Long>,
        keyOf: (T) -> MergedSeqKey?,
        timestampOf: (T) -> Long,
    ): List<T> = items.sortedWith(
        compareByDescending<T> { item -> keyOf(item)?.let { seq[it] } ?: Long.MIN_VALUE }
            .thenByDescending(timestampOf)
    )

    // ------------------------------------------------------------------
    // #1321 merged-call-seq rule: within one source seq rises with
    // source_id; broken tables renumber once, per source by source_id,
    // the sources merged by time with a never-backwards per-source time.
    // ------------------------------------------------------------------

    private fun bySourceId(a: MergedSeqKey, b: MergedSeqKey): Int {
        val an = a.sourceId.toLongOrNull()
        val bn = b.sourceId.toLongOrNull()
        return when {
            an != null && bn != null -> an.compareTo(bn)
            else -> a.sourceId.compareTo(b.sourceId)
        }
    }

    /**
     * #1321 detector part 1: some source's persisted seqs do not rise with
     * source_id among the encountered rows (old calls listed for the first
     * time past a raised cap, or an already wrong database). Rows outside
     * the encounter are invisible and are left until they surface.
     */
    fun mergedCallSeqSeqNotRising(
        seqs: Map<MergedSeqKey, Long>,
        encounterKeys: List<MergedSeqKey>,
    ): Boolean {
        val bySource = encounterKeys.groupBy { it.source }
        for ((source, keys) in bySource) {
            val rows = keys.distinct().sortedWith(Comparator { a, b -> bySourceId(a, b) })
                .mapNotNull { key -> seqs[key]?.let { seq -> key to seq } }
            if (rows.size < 2) continue
            var previous = rows.first().second
            for ((key, seq) in rows.drop(1)) {
                if (seq <= previous) return true
                previous = seq
            }
        }
        return false
    }

    /**
     * #1321 detector part 2 (cross-source): a newly listed old row (a new
     * key that is not its source's newest arrival) sits above a row whose
     * never-backwards per-source time is newer, i.e. the sources are not
     * merged by time. Genuine new arrivals (source-newest) keep #609's
     * arrival order and are exempt.
     */
    fun mergedCallSeqTimeViolated(
        seqs: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        monotone: Map<MergedSeqKey, Long>,
        newKeys: Set<MergedSeqKey>,
    ): Boolean {
        val walls = encounter.toMap()
        val withSeq = encounter.filter { (key, _) -> seqs.containsKey(key) && monotone.containsKey(key) }
        if (withSeq.isEmpty()) return false
        val display = withSeq.sortedWith(
            compareByDescending<Pair<MergedSeqKey, Long>> { (key, _) -> seqs.getValue(key) }
                .thenByDescending { (_, wall) -> wall },
        )
        val suffixMax = LongArray(display.size + 1) { Long.MIN_VALUE }
        for (i in display.indices.reversed()) {
            val t = monotone.getValue(display[i].first)
            suffixMax[i] = maxOf(suffixMax[i + 1], t)
        }
        for ((index, pair) in display.withIndex()) {
            val key = pair.first
            if (key !in newKeys) continue
            if (sourceNewest(key, encounter.map { it.first })) continue
            val t = monotone.getValue(key)
            if (t < suffixMax[index + 1]) return true
        }
        return false
    }

    /** True when [key] carries the newest source_id of its source in [keys]. */
    private fun sourceNewest(key: MergedSeqKey, keys: List<MergedSeqKey>): Boolean {
        val same = keys.filter { it.source == key.source }
        val numeric = same.mapNotNull { it.sourceId.toLongOrNull() }
        val own = key.sourceId.toLongOrNull() ?: return false
        return numeric.all { it <= own }
    }

    /**
     * #1321 renumber plan for the encountered rows of a broken table: per
     * source by source_id ascending walk a never-backwards wall time
     * (running max, so a clock jump cannot reorder new calls), then merge
     * the sources by that time (newest first, source_id descending inside
     * a source) and hand out seqs that rise with source_id per source.
     * Returns empty when nothing is broken; otherwise the new seq of every
     * encountered row that has one.
     *
     * [highWater] is the highest seq ever used in the table (max of the
     * table's MAX(seq) and sqlite_sequence): the plan starts every new
     * number ABOVE it, so no number another row still has is handed out
     * (seq is INTEGER PRIMARY KEY) and no number is ever reused.
     */
    fun mergedCallSeqRepair(
        seqs: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        newKeys: Set<MergedSeqKey> = emptySet(),
        highWater: Long = 0L,
    ): Map<MergedSeqKey, Long> {
        val keys = encounter.map { it.first }
        val walls = encounter.toMap()
        val sources = keys.map { it.source }.distinct()
        // Per-source never-backwards time: running max walking source_id up.
        val monotone = mutableMapOf<MergedSeqKey, Long>()
        for (source in sources) {
            val rows = keys.filter { it.source == source }.distinct()
                .sortedWith(Comparator { a, b -> bySourceId(a, b) })
            var running = Long.MIN_VALUE
            for (key in rows) {
                val wall = walls[key] ?: continue
                if (wall > running) running = wall
                monotone[key] = running
            }
        }
        val broken = mergedCallSeqSeqNotRising(seqs, keys) ||
            mergedCallSeqTimeViolated(seqs, encounter, monotone, newKeys)
        if (!broken) return emptyMap()
        val renumberable = keys.distinct().filter { it in seqs }
        if (renumberable.isEmpty()) return emptyMap()
        val untouchedMax = seqs.filterKeys { it !in renumberable.toSet() }.values.maxOrNull() ?: 0L
        // Start ABOVE the highest seq ever used (and above every row left
        // untouched), so the row-by-row UPDATE can never collide with a seq
        // another row still has and no number is reused.
        val base = maxOf(untouchedMax, highWater)
        val ordered = renumberable.sortedWith(
            compareByDescending<MergedSeqKey> { monotone[it] ?: Long.MIN_VALUE }
                .thenByDescending { it.sourceId.toLongOrNull() ?: 0L }
                .thenBy { it.source },
        )
        val plan = mutableMapOf<MergedSeqKey, Long>()
        val count = ordered.size
        for ((index, key) in ordered.withIndex()) {
            plan[key] = base + (count - index)
        }
        return plan
    }
}

/** Call-recents rows keyed by their per-store persisted insert id. */
fun UnifiedCallRecord.mergedSeqKey(): MergedSeqKey? = MergedSeqOrdering.callKey(this)

/** Convenience overload binding the two call-log fields for sorting. */
fun sortMergedCallRecords(
    records: List<UnifiedCallRecord>,
    seq: Map<MergedSeqKey, Long>,
): List<UnifiedCallRecord> = MergedSeqOrdering.sortByMergedSeq(
    records, seq, UnifiedCallRecord::mergedSeqKey, UnifiedCallRecord::timestampMs,
)

/** Convenience overload binding conversation identity + display wall stamp. */
fun sortMergedConversations(
    conversations: List<VoipConversation>,
    seq: Map<MergedSeqKey, Long>,
): List<VoipConversation> = MergedSeqOrdering.sortByMergedSeq(
    conversations, seq, MergedSeqOrdering::conversationKey, VoipConversation::lastTimestampMs,
)
