package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #609 follow-up merged-display ordering: one persisted unified seq per
 * (source, source_id) row identity replaces the wall-timestamp cross-stream
 * sorts in merged call recents and merged conversations. These tests drive
 * the pure assignment/sort core the SQLite adapters use, simulating
 * successive refresh publications: a row first seen in a later refresh
 * receives a seq above every earlier row, so clock jumps (backward or
 * forward) between arrivals cannot reorder either merged list, and known
 * rows keep their seq across refreshes.
 */
class MergedSeqOrdering609Test {

    private fun sipCall(id: Long, ts: Long) = UnifiedCallRecord(
        uniqueKey = "sip_$id",
        localDbId = id,
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "PBX",
        remoteNumber = "+15550100",
        remoteName = "R",
        direction = CallDirection.INCOMING,
        timestampMs = ts,
        durationSec = 0L,
    )

    private fun cellCall(id: Long, ts: Long) = UnifiedCallRecord(
        uniqueKey = "cell_$id",
        systemCallLogId = id,
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = "+15550101",
        remoteName = "C",
        direction = CallDirection.INCOMING,
        timestampMs = ts,
        durationSec = 0L,
    )

    private fun conversation(
        threadKey: String,
        ts: Long,
        lastMessageId: String? = null,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
    ) = VoipConversation(
        threadKey = threadKey,
        accountId = if (transport == VoipMessageTransport.CARRIER_SMS) "carrier:1" else "acc-1",
        remoteAddress = threadKey.substringAfter('|', threadKey),
        remoteDisplayName = threadKey,
        lastMessagePreview = "preview",
        lastTimestampMs = ts,
        unreadCount = 0,
        transport = transport,
        lastMessageId = lastMessageId,
    )

    private fun callKeys(records: List<UnifiedCallRecord>) =
        records.mapNotNull { it.mergedSeqKey() }

    // ------------------------------------------------------------------
    // Call recents: cross-stream backward/forward jumps
    // ------------------------------------------------------------------

    @Test
    fun backwardJumpAcrossStreamsKeepsArrivalOrderInMergedCalls() {
        // Refresh 1: SIP call at wall 1000. Clock jumps backward; refresh 2
        // adds a cellular call stamped 900; refresh 3 adds a SIP call
        // stamped 800. Arrival order must win at every step; wall order
        // (the old merged sort) would keep refresh-1's row on top forever.
        var seqs = MergedSeqOrdering.assign(emptyMap(), callKeys(listOf(sipCall(1, 1000L))))
        val after2 = listOf(sipCall(1, 1000L), cellCall(7, 900L))
        seqs = MergedSeqOrdering.assign(seqs, callKeys(after2))
        assertEquals(
            listOf("cell_7", "sip_1"),
            sortMergedCallRecords(after2, seqs).map { it.uniqueKey },
        )

        val after3 = listOf(sipCall(2, 800L), sipCall(1, 1000L), cellCall(7, 900L))
        seqs = MergedSeqOrdering.assign(seqs, callKeys(after3))
        assertEquals(
            listOf("sip_2", "cell_7", "sip_1"),
            sortMergedCallRecords(after3, seqs).map { it.uniqueKey },
        )
    }

    @Test
    fun forwardJumpDoesNotFutureDateReorderMergedCalls() {
        // A far-future-stamped SIP call arrives FIRST; a later cellular
        // call stamped near epoch must still land above it.
        var seqs = MergedSeqOrdering.assign(emptyMap(), callKeys(listOf(sipCall(1, 999999L))))
        val merged = listOf(sipCall(1, 999999L), cellCall(3, 100L))
        seqs = MergedSeqOrdering.assign(seqs, callKeys(merged))
        assertEquals(
            listOf("cell_3", "sip_1"),
            sortMergedCallRecords(merged, seqs).map { it.uniqueKey },
        )
    }

    @Test
    fun firstSeedPreservesNewestFirstEncounterBlocksNotInverted() {
        // One seeding refresh over pre-existing history: encounter order is
        // SIP block newest-first, then cellular newest-first. Seq DESC
        // must reproduce it (a naive increasing assignment in encounter
        // order would put the oldest row of each block on top).
        val encounter = listOf(sipCall(9, 900L), sipCall(8, 800L), cellCall(5, 500L), cellCall(4, 400L))
        val seqs = MergedSeqOrdering.assign(emptyMap(), callKeys(encounter))
        assertEquals(
            encounter.map { it.uniqueKey },
            sortMergedCallRecords(encounter, seqs).map { it.uniqueKey },
        )
    }

    @Test
    fun seqAssignmentIsStableAcrossRefreshes() {
        val first = listOf(sipCall(1, 1000L), cellCall(2, 900L))
        val seqs1 = MergedSeqOrdering.assign(emptyMap(), callKeys(first))
        // Same visible rows again: identical map (no renumbering).
        assertEquals(seqs1, MergedSeqOrdering.assign(seqs1, callKeys(first)))
        // A new arrival must not renumber known rows.
        val grown = listOf(sipCall(3, 1100L)) + first
        val seqs2 = MergedSeqOrdering.assign(seqs1, callKeys(grown))
        seqs1.forEach { (key, seq) -> assertEquals(seq, seqs2.getValue(key)) }
        assertTrue(seqs2.getValue(MergedSeqKey("sip", "3")) > (seqs1.values.max()))
    }

    @Test
    fun missingSeqFallsBackToWallTiebreakOnly() {
        // Adapter-failure degradation: empty seq map sorts by timestamp
        // DESC (the pre-#609 behaviour) for that publication only.
        val rows = listOf(sipCall(1, 100L), cellCall(2, 900L))
        assertEquals(
            listOf("cell_2", "sip_1"),
            sortMergedCallRecords(rows, emptyMap()).map { it.uniqueKey },
        )
        assertNull(UnifiedCallRecord(
            uniqueKey = "x", transportType = CallTransportType.SIP, lineId = null,
            lineLabel = "", remoteNumber = "", remoteName = "",
            direction = CallDirection.INCOMING, timestampMs = 0L, durationSec = 0L,
        ).mergedSeqKey())
    }

    // ------------------------------------------------------------------
    // Conversations: same mechanism keyed on the last message
    // ------------------------------------------------------------------

    @Test
    fun backwardJumpKeepsArrivalOrderInMergedConversations() {
        // SIP thread A last message a1 (wall 1000) seeds first. Clock jumps
        // back: A's next message a2 is stamped 800 and a carrier thread B
        // arrives stamped 900 in the same refresh. B must not outrank A:
        // both are newly seen, A is encountered in the earlier (SIP) block,
        // and reverse-encounter assignment gives A the higher seq.
        val a1 = conversation("acc-1|alice", 1000L, lastMessageId = "a1")
        var seqs = MergedSeqOrdering.assign(
            emptyMap(), listOf(MergedSeqOrdering.conversationKey(a1)),
        )
        val a2 = conversation("acc-1|alice", 800L, lastMessageId = "a2")
        val b1 = conversation(
            "carrier:1|2125550101", 900L, lastMessageId = "carrier:41",
            transport = VoipMessageTransport.CARRIER_SMS,
        )
        val merged = listOf(a2, b1)
        seqs = MergedSeqOrdering.assign(
            seqs, merged.map(MergedSeqOrdering::conversationKey),
        )
        assertEquals(
            listOf("acc-1|alice", "carrier:1|2125550101"),
            sortMergedConversations(merged, seqs).map { it.threadKey },
        )
    }

    @Test
    fun newLastMessageBumpsThreadAboveFarFutureWallStamp() {
        // Thread B's last message is stamped far in the future. A's thread
        // receives a new message later (stamped 100 after a backward jump):
        // A's new last-message identity must bump A above B regardless.
        var seqs = MergedSeqOrdering.assign(
            emptyMap(),
            listOf(
                MergedSeqOrdering.conversationKey(
                    conversation("carrier:1|2125550101", 999999L, lastMessageId = "carrier:9",
                        transport = VoipMessageTransport.CARRIER_SMS),
                ),
                MergedSeqOrdering.conversationKey(
                    conversation("acc-1|alice", 1000L, lastMessageId = "a1"),
                ),
            ),
        )
        val bumped = listOf(
            conversation("acc-1|alice", 100L, lastMessageId = "a2"),
            conversation("carrier:1|2125550101", 999999L, lastMessageId = "carrier:9",
                transport = VoipMessageTransport.CARRIER_SMS),
        )
        seqs = MergedSeqOrdering.assign(
            seqs, bumped.map(MergedSeqOrdering::conversationKey),
        )
        assertEquals(
            listOf("acc-1|alice", "carrier:1|2125550101"),
            sortMergedConversations(bumped, seqs).map { it.threadKey },
        )
    }

    @Test
    fun conversationKeyUsesLastMessageIdWithThreadKeyFallback() {
        assertEquals(
            MergedSeqKey("voip", "a2"),
            MergedSeqOrdering.conversationKey(
                conversation("acc-1|alice", 1L, lastMessageId = "a2"),
            ),
        )
        assertEquals(
            MergedSeqKey("carrier", "carrier:41"),
            MergedSeqOrdering.conversationKey(
                conversation("carrier:1|2125550101", 1L, lastMessageId = "carrier:41",
                    transport = VoipMessageTransport.CARRIER_SMS),
            ),
        )
        // Stub without a last-message id: stable thread-key identity.
        assertEquals(
            MergedSeqKey("carrier", "mms:1|peer"),
            MergedSeqOrdering.conversationKey(
                conversation("mms:1|peer", 0L, transport = VoipMessageTransport.CARRIER_SMS),
            ),
        )
        assertEquals(
            MergedSeqKey("carrier", "blocked:12"),
            MergedSeqOrdering.blockedFolderKey("blocked:12"),
        )
    }

    // ------------------------------------------------------------------
    // Prune bound
    // ------------------------------------------------------------------

    @Test
    fun pruneOnlyAboveThresholdAndKeepsOnlyVisibleKeys() {
        val visible = (1..3).map { MergedSeqKey("sip", it.toString()) }.toSet()
        val small = visible.associateWith { 1L }
        // Below the bound nothing is pruned, even off-screen keys.
        assertEquals(small, MergedSeqOrdering.prune(small, emptySet()))
        assertTrue(!MergedSeqOrdering.shouldPrune(small.size))

        val big = (1..6000).associate { MergedSeqKey("sip", it.toString()) to it.toLong() }
        assertTrue(MergedSeqOrdering.shouldPrune(big.size))
        val pruned = MergedSeqOrdering.prune(big, visible)
        assertEquals(visible, pruned.keys)
        // Kept rows retain their original seq values.
        visible.forEach { assertEquals(big.getValue(it), pruned.getValue(it)) }
    }
}
