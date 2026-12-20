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
