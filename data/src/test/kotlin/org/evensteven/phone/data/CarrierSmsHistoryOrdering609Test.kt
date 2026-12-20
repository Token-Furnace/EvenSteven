package org.evensteven.phone.data

import org.evensteven.phone.data.CarrierSmsHistoryMapper.CarrierSmsRow
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_INBOX
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #609 follow-up ordering: the provider's own monotonic insert key
 * (Telephony.Sms._ID / MMS _id -> providerId) is PRIMARY; wall timestamps stay
 * display-only. Clock jumps (backward/forward) between arrivals must not
 * reorder thread messages or conversations; ties fall to the SMS-before-MMS
 * table rank (only when ids collide across tables) and then to threadKey
 * ascending - deterministic and clock-immune, never encounter order.
 */
class CarrierSmsHistoryOrdering609Test {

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
    fun equalMaxKeyReversedEncounterStillThreadKeyAscending() {
        // Same max key on both threads (colliding providerId, same table rank):
        // encounter order must not decide. Reversed encounter input still
        // resolves to threadKey ascending - deterministic, clock-immune.
        val rows = listOf(
            row(7, address = "+12125550102", dateMs = 500L, body = "second"),
            row(7, address = "+12125550101", dateMs = 500L, body = "first"),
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
    fun distinctWallTimestampsDoNotReorderInsertionOrderInThread() {
        // Row 40 arrives first stamped 900; the clock jumps backward before
        // row 41 arrives stamped 100. Insertion order keeps 40 first although
        // its wall stamp is later; wall is display-only.
        val rows = listOf(
            row(40, dateMs = 900L, body = "first-inserted"),
            row(41, dateMs = 100L, body = "second-inserted"),
        )
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val threadKey = conversations.single().threadKey
        assertEquals(
            listOf("first-inserted", "second-inserted"),
            byThread.getValue(threadKey).map { it.body },
        )
        // newest-row pick stays latest-by-insertion: preview + display wall of
        // the latest-inserted row (41), not the wall-newest (40).
        assertEquals("second-inserted", conversations.single().lastMessagePreview)
        assertEquals(100L, conversations.single().lastTimestampMs)
    }

    @Test
    fun forwardJumpKeepsInsertionOrderInThread() {
        // Row 50 arrives first stamped far-future 9000; the clock jumps back
        // before row 51 arrives stamped 100. Insertion keeps 50 first.
        val rows = listOf(
            row(50, dateMs = 9000L, body = "future-stamp"),
            row(51, dateMs = 100L, body = "back-stamp"),
        )
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val threadKey = conversations.single().threadKey
        assertEquals(
            listOf("future-stamp", "back-stamp"),
            byThread.getValue(threadKey).map { it.body },
        )
        assertEquals("back-stamp", conversations.single().lastMessagePreview)
        assertEquals(100L, conversations.single().lastTimestampMs)
    }

    @Test
    fun conversationsOrderByLatestInsertionNotWallUnderBackwardJump() {
        // Thread 102's newest row is inserted later but stamped older (clock
        // jumped back between the two threads' last arrivals) than thread
        // 101's only row. Conversations must list 102 first (max providerId
        // per thread DESC); wall lastTimestampMs stays display-only.
        val rows = listOf(
            row(1, address = "+12125550101", dateMs = 900L, body = "thread101-last"),
            row(2, address = "+12125550102", dateMs = 1000L, body = "thread102-older"),
            row(3, address = "+12125550102", dateMs = 800L, body = "thread102-newest"),
        )
        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(
            listOf("carrier:1|2125550102", "carrier:1|2125550101"),
            conversations.map { it.threadKey },
        )
        val thread102 = conversations.first { it.threadKey == "carrier:1|2125550102" }
        assertEquals("thread102-newest", thread102.lastMessagePreview)
        assertEquals(800L, thread102.lastTimestampMs)
    }

    @Test
    fun conversationsCollidingMaxIdsAcrossTablesRankMmsNewerFirst() {
        // Thread 101's last row is an SMS _id 7 (rank 0); thread 102's last row
        // is an MMS _id 7 (rank 1) stamped older by a backward jump. Max keys
        // collide across tables: the table-rank tie (MMS rank 1 newer side)
        // orders 102 first; wall alone would put 101 first.
        val rows = listOf(
            row(7, address = "+12125550101", dateMs = 1000L, body = "sms-last", externalId = null),
            row(7, address = "+12125550102", dateMs = 500L, body = "mms-last", externalId = "mms:7:0"),
        )
        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(
            listOf("carrier:1|2125550102", "carrier:1|2125550101"),
            conversations.map { it.threadKey },
        )
    }

    @Test
    fun threadTableRankSmsBeforeMmsOnCollidingProviderId() {
        // One thread holds an SMS _id 5 and an MMS _id 5 (collision across
        // tables). Ascending insert order puts SMS rank 0 first; wall stamps
        // disagree (MMS stamped earlier) and must not reorder.
        val rows = listOf(
            row(5, dateMs = 1000L, body = "sms-row", externalId = null),
            row(5, dateMs = 400L, body = "mms-row", externalId = "mms:5:1"),
        )
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val threadKey = conversations.single().threadKey
        assertEquals(
            listOf("sms-row", "mms-row"),
            byThread.getValue(threadKey).map { it.body },
        )
        // latest-inserted pick = MMS row (rank 1 newer side of the collision).
        assertEquals("mms-row", conversations.single().lastMessagePreview)
        assertEquals(400L, conversations.single().lastTimestampMs)
    }
}
