package org.evensteven.phone.sms

import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #609 follow-up blocked-folder ordering: blocked_sms.id AUTOINCREMENT insert
 * order PRIMARY, wall timestampMs display-only. Clock jumps between arrivals
 * must not reorder the folder or swap the latest-inserted kept rows.
 */
class ProofBlockedOrdering609Test {

    private fun blocked(id: String, timestampMs: Long, body: String = "b") = VoipMessage(
        id = "blocked:$id",
        threadKey = CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY,
        accountId = "carrier:blocked",
        remoteAddress = "+12125550101",
        remoteDisplayName = "+12125550101",
        body = body,
        direction = VoipMessageDirection.INCOMING,
        status = VoipMessageStatus.RECEIVED,
        transport = VoipMessageTransport.CARRIER_SMS,
        timestampMs = timestampMs,
        isRead = true,
    )

    @Test
    fun laterTextSuppliesPreviewAfterAnOlderPicture() {
        val picture = blocked("1", 1_001, "photo").copy(id = "mms:99:8")
        val text = blocked("2", 1_002, "text")
        val history = ProofCarrierSmsHistorySupport().blockedHistory(listOf(text), listOf(picture))
        assertEquals(listOf(picture, text), history)
        assertEquals(text.id, history.last().id)
    }

    @Test
    fun laterPictureSuppliesPreviewAfterAnOlderTextInTheSameSecond() {
        val picture = blocked("1", 1_002, "photo").copy(id = "mms:99:8")
        val text = blocked("2", 1_001, "text")
        val history = ProofCarrierSmsHistorySupport().blockedHistory(listOf(text), listOf(picture))
        assertEquals(listOf(text, picture), history)
        assertEquals("mms:99:8", history.last().id)
    }

    @Test
    fun backwardJumpBetweenTwoBlockedRowsKeepsInsertOrder() {
        // Row id 100 arrives stamped 1000; the clock jumps backward before row
        // id 101 arrives stamped 800. Insertion order keeps 100 first; the
        // folder stays oldest-first among kept with 101 (latest-inserted) last.
        val rows = listOf(blocked("100", 1000L, "first"), blocked("101", 800L, "second"))
        val kept = ProofCarrierSmsHistorySupport().keepLatestBlockedRows(rows)
        assertEquals(listOf("first", "second"), kept.map { it.body })
        assertEquals(listOf("blocked:100", "blocked:101"), kept.map { it.id })
    }

    @Test
    fun forwardJumpKeepsInsertOrderAndLatestInsertedLast() {
        val rows = listOf(blocked("200", 9000L, "future"), blocked("201", 100L, "back"))
        val kept = ProofCarrierSmsHistorySupport().keepLatestBlockedRows(rows)
        assertEquals(listOf("future", "back"), kept.map { it.body })
        assertEquals("back", kept.last().body)
        assertEquals(100L, kept.last().timestampMs)
    }

    @Test
    fun capKeepsLatestInserted500OldestFirstAmongKept() {
        // 600 rows inserted id 1..600; walls run newest-first with id (clock
        // backward across the whole history). The cap must keep ids 101..600
        // (latest-inserted 500), oldest-first among kept; wall-newest rows
        // (ids 1..100, stamped far future) must be dropped by arrival.
        val rows = (1..600).map { i -> blocked(i.toString(), timestampMs = (601L - i) * 10L) }
        val kept = ProofCarrierSmsHistorySupport().keepLatestBlockedRows(rows)
        assertEquals(500, kept.size)
        assertEquals((101L..600L).toList(), kept.map { it.id.removePrefix("blocked:").toLong() })
        assertEquals((101..600).toList().map { (601L - it) * 10L }, kept.map { it.timestampMs })
    }

    @Test
    fun unparseableIdSortsOldestFirstAndDropsFirstOverCap() {
        val rows = (1..600).map { i -> blocked(i.toString(), timestampMs = (601L - i) * 10L) } +
            blocked("bad", timestampMs = 999_999L, body = "unparseable")
        val kept = ProofCarrierSmsHistorySupport().keepLatestBlockedRows(rows)
        assertEquals(500, kept.size)
        assertEquals(true, kept.none { it.id == "blocked:bad" })
        assertEquals((101L..600L).toList(), kept.map { it.id.removePrefix("blocked:").toLong() })
    }
}
