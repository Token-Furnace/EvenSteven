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
    // #1328 merged-call-seq rule: ONE-TIME repair renumbers every listed
    // call by its wall time (newest first, tie source_id); afterwards new
    // calls keep #609 arrival order. Exception (#1334): a new row older
    // than one day than the phone clock NOW did not just arrive — place it
    // by time (renumber again by time when that happens). After a clock
    // jump new calls are close to now, so they stay on top.
    // ------------------------------------------------------------------

    /** More than this age vs the phone clock NOW: a new row did not just arrive. */
    const val OLD_ARRIVAL_WINDOW_MS = 86_400_000L // one day

    /**
     * #1328 one-time renumber plan: every listed call renumbered by its
     * wall time, newest first, tie source_id descending (then source, so
     * the order is total). Numbers start ABOVE the highest seq ever used
     * ([highWater] = max of the table's MAX(seq) and sqlite_sequence, and
     * above every row left untouched) handed out top-first, so seq DESC
     * reproduces the time order exactly, the row-by-row UPDATE can never
     * collide with a seq another row still has (seq INTEGER PRIMARY KEY)
     * and no number is ever reused. Rows outside the encounter are
     * invisible and keep their seqs until they surface.
     */
    fun renumberByWallTimePlan(
        seqs: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        highWater: Long = 0L,
    ): Map<MergedSeqKey, Long> {
        val walls = encounter.toMap()
        val renumberable = encounter.map { it.first }.distinct().filter { it in seqs }
        if (renumberable.isEmpty()) return emptyMap()
        val renumbered = renumberable.toSet()
        val untouchedMax = seqs.filterKeys { it !in renumbered }.values.maxOrNull() ?: 0L
        val base = maxOf(untouchedMax, highWater)
        val ordered = renumberable.sortedWith(
            compareByDescending<MergedSeqKey> { walls[it] ?: Long.MIN_VALUE }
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

    /**
     * #1328 exception: true when a newly listed row (a key first seen this
     * publication) carries a wall time more than one day older than the
     * phone clock NOW, so it did not just arrive (#1334 restored old calls,
     * cap-raise old listings, call-log access granted later). Such rows
     * place by time: the caller renumbers again by time when this fires.
     * After a clock jump new calls are close to now and stay on top.
     */
    fun hasOldArrival(
        newKeys: Set<MergedSeqKey>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        nowMs: Long,
    ): Boolean {
        val walls = encounter.toMap()
        val cutoff = nowMs - OLD_ARRIVAL_WINDOW_MS
        return newKeys.any { key -> (walls[key] ?: Long.MAX_VALUE) < cutoff }
    }

    /**
     * #1328/#1321 self-heal: a row whose call-log wall time is more than one
     * day older than the phone clock NOW must not sit above rows that are
     * recent relative to NOW. This catches a previously-inserted key that was
     * given a top AUTOINCREMENT seq but never renumbered by wall time (e.g.
     * the old-arrival decision was missed, or the renumber did not follow the
     * insert) so it is no longer "new" and [hasOldArrival] cannot see it again.
     * When such a misplaced old row exists, the caller renumbers by wall time.
     * Recent-vs-recent ordering is left to #609 arrival order when no old row
     * is misplaced.
     */
    fun hasMisplacedOldArrival(
        seqs: Map<MergedSeqKey, Long>,
        encounter: List<Pair<MergedSeqKey, Long>>,
        nowMs: Long,
    ): Boolean {
        val cutoff = nowMs - OLD_ARRIVAL_WINDOW_MS
        var maxOldSeq = Long.MIN_VALUE
        var minRecentSeq = Long.MAX_VALUE
        var hasOld = false
        var hasRecent = false
        for ((key, wall) in encounter) {
            val seq = seqs[key] ?: continue
            if (wall < cutoff) {
                hasOld = true
                if (seq > maxOldSeq) maxOldSeq = seq
            } else {
                hasRecent = true
                if (seq < minRecentSeq) minRecentSeq = seq
            }
        }
        return hasOld && hasRecent && maxOldSeq > minRecentSeq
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
