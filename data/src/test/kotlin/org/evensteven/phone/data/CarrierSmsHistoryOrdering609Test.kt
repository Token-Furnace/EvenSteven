package org.evensteven.phone.data

import org.evensteven.phone.data.CarrierSmsHistoryMapper.CarrierSmsRow
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_INBOX
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #609 ordering: wall timestamps stay display-only; equal-timestamp ties and
 * cap boundaries fall back to the provider insert order (providerId), in the
 * display direction. Fake-clock backward jumps between two messages must not
 * reorder tied rows by encounter order.
 */
class CarrierSmsHistoryOrdering609Test {

    private fun row(
        providerId: Long,
        subscriptionId: Int = 1,
        address: String = "+12125550101",
        body: String = "hello",
        dateMs: Long = providerId * 1_000L,
        type: Int = MESSAGE_TYPE_INBOX,
        read: Boolean = true,
    ) = CarrierSmsRow(
        providerId, subscriptionId, address, body, dateMs, type, read,
    )

    @Test
    fun tiedThreadsOrderNewestInsertedFirstNotEncounterOrder() {
        // Two threads whose last messages carry equal wall timestamps. The rows
        // arrive oldest-inserted thread first (encounter order a clock jump can
        // produce); conversations must still order newest inserted first.
        val rows = listOf(
            row(10, address = "+12125550101", dateMs = 500L, body = "old-thread"),
            row(20, address = "+12125550102", dateMs = 500L, body = "new-thread"),
        )
        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(
            listOf("carrier:1|2125550102", "carrier:1|2125550101"),
            conversations.map { it.threadKey },
        )
    }

    @Test
    fun tiedThreadsSameProviderIdKeepEncounterOrder() {
        val rows = listOf(
            row(7, address = "+12125550101", dateMs = 500L, body = "first"),
            row(7, address = "+12125550102", dateMs = 500L, body = "second"),
        )
        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(
            listOf("carrier:1|2125550101", "carrier:1|2125550102"),
            conversations.map { it.threadKey },
        )
    }

    @Test
    fun backwardJumpBetweenTwoMessagesKeepsInsertOrderInThread() {
        // Message A arrives, the clock jumps backward, then message B arrives
        // stamped with the same wall millisecond. Ascending thread display
        // must keep the older provider row first (insert order), newest last.
        val rows = listOf(
            row(30, dateMs = 1000L, body = "a"),
            row(31, dateMs = 1000L, body = "b"),
        )
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val threadKey = conversations.single().threadKey
        assertEquals(
            listOf("a", "b"),
            byThread.getValue(threadKey).map { it.body },
        )
        assertEquals(1000L, conversations.single().lastTimestampMs)
        assertEquals("b", conversations.single().lastMessagePreview)
    }

    @Test
    fun distinctWallTimestampsStillOrderByWall() {
        val rows = listOf(
            row(40, dateMs = 900L, body = "later-stamp"),
            row(41, dateMs = 100L, body = "earlier-stamp"),
        )
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val threadKey = conversations.single().threadKey
        assertEquals(
            listOf("earlier-stamp", "later-stamp"),
            byThread.getValue(threadKey).map { it.body },
        )
    }
}
