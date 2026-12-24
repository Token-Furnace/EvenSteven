package org.evensteven.phone.data

import org.evensteven.phone.data.CarrierSmsHistoryMapper.CarrierSmsRow
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_INBOX
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1110: the history load used to cap newest-first across all threads
 * (500 SMS / 40 MMS), so conversations whose rows were all older than
 * the cap vanished, and older messages inside kept threads were dropped
 * with them. The reader now loads every row; these mapper-seam tests pin
 * what that must retain: every conversation (even one whose rows all sit
 * beyond row 500) with its full history, in #609 insert-order.
 */
class CarrierSmsHistoryCap1110Test {

    private fun row(
        providerId: Long,
        subscriptionId: Int = 1,
        address: String = "+12125550101",
        body: String = "hello",
        dateMs: Long = 1_000L,
        type: Int = MESSAGE_TYPE_INBOX,
        read: Boolean = true,
        externalId: String? = null,
    ) = CarrierSmsRow(
        providerId, subscriptionId, address, body, dateMs, type, read,
        externalId = externalId,
    )

    @Test
    fun oldestConversationEntirelyBeyondRow500IsRetainedWithFullHistory() {
        // 620 rows: the oldest thread owns ids 1..20 (all older than the
        // newest-500 window), the rest belongs to a newer thread.
        val rows = mutableListOf<CarrierSmsRow>()
        for (i in 1..20) rows += row(i.toLong(), address = "+12125550101", body = "old-$i")
        for (i in 21..620) rows += row(i.toLong(), address = "+12125550102", body = "new-${i - 20}")
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val keys = conversations.map { it.threadKey }.toSet()
        assertTrue("the oldest conversation must be listed", keys.contains("carrier:1|2125550101"))
        assertTrue("the newest conversation must be listed", keys.contains("carrier:1|2125550102"))
        val old = byThread.getValue("carrier:1|2125550101")
        assertEquals("every older message inside the old thread retained", 20, old.size)
        assertEquals("old-20", old.last().body)
        assertEquals("old-20", conversations.first { it.threadKey == "carrier:1|2125550101" }.lastMessagePreview)
        val fresh = byThread.getValue("carrier:1|2125550102")
        assertEquals(600, fresh.size)
        assertEquals("new-600", fresh.last().body)
    }

    @Test
    fun singleConversationWithMoreThan500RowsKeepsEveryRowInInsertOrder() {
        // 600 rows of one thread: the old newest-500 cap kept only the 500
        // newest globally; every row must survive now, oldest first by _id.
        val rows = (1..600).map { i -> row(i.toLong(), address = "+12125550101", body = "m$i") }
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(1, conversations.size)
        val thread = byThread.getValue(conversations.single().threadKey)
        assertEquals(600, thread.size)
        assertEquals((1..600).map { "m$it" }, thread.map { it.body })
        assertEquals("m600", conversations.single().lastMessagePreview)
    }

    @Test
    fun clockJumpInsideAnOverCapThreadKeepsInsertOrder609() {
        // rows inserted 1..505; the clock jumps backward before 505 arrives
        // stamped older than every earlier row. Insert order (_id) must still
        // rule inside the thread; wall date stays display-only.
        val rows = (1..504).map { i -> row(i.toLong(), address = "+12125550101", body = "a$i", dateMs = 10_000L * i) } +
            row(505L, address = "+12125550101", body = "jumped", dateMs = 5L)
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val thread = byThread.getValue(conversations.single().threadKey)
        assertEquals(505, thread.size)
        assertEquals("jumped", thread.last().body)
        assertEquals("jumped", conversations.single().lastMessagePreview)
        assertEquals(5L, conversations.single().lastTimestampMs)
    }

    @Test
    fun conversationsOrderNewestInsertedFirstAcrossOverCapThreads() {
        // oldest thread entirely beyond row 500, newest thread inside it:
        // list order must stay newest-first by each thread's latest key.
        val rows = mutableListOf<CarrierSmsRow>()
        for (i in 1..20) rows += row(i.toLong(), address = "+12125550101", body = "old")
        for (i in 21..620) rows += row(i.toLong(), address = "+12125550102", body = "new")
        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(
            listOf("carrier:1|2125550102", "carrier:1|2125550101"),
            conversations.map { it.threadKey },
        )
    }

    @Test
    fun pictureRowsBeyond40AreRetainedWithTheirThread() {
        // 60 picture rows of one thread (MMS external ids, independent low
        // counter) beyond the old newest-40 MMS cap: all retained, insert
        // order by providerId within the table.
        val rows = (1..60).map { i ->
            row(i.toLong(), address = "+12125550101", body = "pic$i", dateMs = 1_000L * i, externalId = "mms:$i:0")
        }
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(1, conversations.size)
        val thread = byThread.getValue(conversations.single().threadKey)
        assertEquals(60, thread.size)
        assertEquals((1..60).map { "pic$it" }, thread.map { it.body })
    }
}
