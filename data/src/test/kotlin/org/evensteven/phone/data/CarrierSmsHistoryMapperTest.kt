package org.evensteven.phone.data

import org.evensteven.phone.data.CarrierSmsHistoryMapper.CarrierSmsRow
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_DRAFT
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_FAILED
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_INBOX
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_OUTBOX
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_QUEUED
import org.evensteven.phone.data.CarrierSmsHistoryMapper.MESSAGE_TYPE_SENT
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #42 overnight §1-B: provider rows -> unified Messages model.
 * Grouping (subscription + canonical digits), status mapping, unread
 * counting, ordering, and the carrier:-namespaced ids/keys.
 */
class CarrierSmsHistoryMapperTest {

    private fun row(
        providerId: Long,
        subscriptionId: Int = 1,
        address: String = "+12125550101",
        body: String = "hello",
        dateMs: Long = 20_000L - providerId * 1_000L,
        type: Int = MESSAGE_TYPE_INBOX,
        read: Boolean = true,
        delivered: Boolean = false,
        unconfirmed: Boolean = false,
    ) = CarrierSmsRow(
        providerId, subscriptionId, address, body, dateMs, type, read,
        delivered, unconfirmed,
    )

    @Test
    fun formatVariantsGroupIntoOneThread() {
        val rows = listOf(
            row(1, address = "+12125550101", body = "one"),
            row(2, address = "12125550101", body = "two"),
            row(3, address = "+1 (212) 555-0101", body = "three"),
            row(4, address = "2125550101", body = "four"),
        )

        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)

        assertEquals(1, conversations.size)
        assertEquals("carrier:1|2125550101", conversations[0].threadKey)
        assertEquals("carrier:1", conversations[0].accountId)
        assertEquals(VoipMessageTransport.CARRIER_SMS, conversations[0].transport)
        assertEquals(
            listOf("one", "two", "three", "four"),
            byThread.getValue(conversations[0].threadKey).map { it.body },
        )
        assertEquals(
            "carrier:1",
            byThread.getValue(conversations[0].threadKey)[0].accountId,
        )
    }

    @Test
    fun sameAddressOnTwoSubscriptionsStaysTwoThreads() {
        val rows = listOf(
            row(1, subscriptionId = 1),
            row(2, subscriptionId = 2),
        )

        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)

        assertEquals(2, conversations.size)
        assertEquals(
            setOf("carrier:1", "carrier:2"),
            conversations.map { it.accountId }.toSet(),
        )
    }

    @Test
    fun statusAndDirectionMappingPerProviderType() {
        val rows = listOf(
            row(1, type = MESSAGE_TYPE_INBOX, read = false),
            row(2, type = MESSAGE_TYPE_SENT),
            row(3, type = MESSAGE_TYPE_FAILED),
            row(4, type = MESSAGE_TYPE_OUTBOX),
            row(5, type = MESSAGE_TYPE_QUEUED),
            row(6, type = MESSAGE_TYPE_DRAFT),
            row(7, type = 99),
        )

        val (_, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val messages = byThread.getValue("carrier:1|2125550101")

        assertEquals(VoipMessageStatus.RECEIVED, messages[0].status)
        assertEquals(VoipMessageDirection.INCOMING, messages[0].direction)
        assertEquals(false, messages[0].isRead)
        assertEquals(VoipMessageStatus.SENT, messages[1].status)
        assertEquals(VoipMessageDirection.OUTGOING, messages[1].direction)
        assertEquals(VoipMessageStatus.FAILED, messages[2].status)
        assertEquals(VoipMessageStatus.QUEUED, messages[3].status)
        assertEquals(VoipMessageStatus.QUEUED, messages[4].status)
        assertEquals(VoipMessageStatus.QUEUED, messages[5].status)
        assertEquals(VoipMessageStatus.UNKNOWN, messages[6].status)
        assertTrue(messages.all { it.transport == VoipMessageTransport.CARRIER_SMS })
        assertTrue(messages.all { it.threadKey == "carrier:1|2125550101" })
    }

    @Test
    fun unreadCountsOnlyUnreadInbox() {
        val rows = listOf(
            row(1, type = MESSAGE_TYPE_INBOX, read = false),
            row(2, type = MESSAGE_TYPE_INBOX, read = true),
            row(3, type = MESSAGE_TYPE_SENT, read = false),
            row(4, type = MESSAGE_TYPE_INBOX, read = false),
        )

        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)

        assertEquals(2, conversations[0].unreadCount)
    }

    @Test
    fun conversationsSortNewestFirstMessagesAscendByInsertion() {
        // Clock-jump rows: within thread ...101 row 3 arrives later but is
        // stamped older (500 < 1000); within thread ...102 row 4 arrives later
        // stamped older than row 2 (800 < 900 after the jump). Insertion order
        // (providerId asc) must win everywhere; wall stays display-only.
        val rows = listOf(
            row(1, address = "+12125550101", dateMs = 1000L, body = "a1"),
            row(2, address = "+12125550102", dateMs = 900L, body = "b1"),
            row(3, address = "+12125550101", dateMs = 500L, body = "a2"),
            row(4, address = "+12125550102", dateMs = 800L, body = "b2"),
        )

        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)

        // thread ...102 carries max providerId 4 > 3: newest-first by insertion.
        assertEquals("carrier:1|2125550102", conversations[0].threadKey)
        // display-only wall of the latest-inserted row (4, stamped 800).
        assertEquals(800L, conversations[0].lastTimestampMs)
        assertEquals("b2", conversations[0].lastMessagePreview)
        assertEquals(
            listOf("a1", "a2"),
            byThread.getValue("carrier:1|2125550101").map { it.body },
        )
        assertEquals(
            listOf("b1", "b2"),
            byThread.getValue("carrier:1|2125550102").map { it.body },
        )
    }

    @Test
    fun previewTruncatesAndIdsAreNamespaced() {
        val longBody = "x".repeat(150)
        val rows = listOf(row(42, body = longBody))

        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)

        assertEquals(100, conversations[0].lastMessagePreview.length)
        val message = byThread.getValue(conversations[0].threadKey).single()
        assertEquals("carrier:42", message.id)
        assertEquals("carrier:1", message.accountId)
    }

    @Test
    fun sentRowWithCompleteStatusMapsDelivered() {
        val rows = listOf(
            row(1, type = MESSAGE_TYPE_SENT, delivered = true),
            row(2, type = MESSAGE_TYPE_SENT),
        )

        val (_, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val messages = byThread.getValue("carrier:1|2125550101")

        assertEquals(VoipMessageStatus.DELIVERED, messages[0].status)
        assertEquals(VoipMessageStatus.SENT, messages[1].status)
    }

    @Test
    fun unconfirmedFailedRowMapsUnknownNotFailed() {
        // Outbox row whose radio never answered (killed process): shown
        // "not confirmed", never offered blind retry (sms-fixes §2/§5).
        val rows = listOf(
            row(1, type = MESSAGE_TYPE_FAILED, unconfirmed = true),
            row(2, type = MESSAGE_TYPE_FAILED),
        )

        val (_, byThread) = CarrierSmsHistoryMapper.mapHistory(rows)
        val messages = byThread.getValue("carrier:1|2125550101")

        assertEquals(VoipMessageStatus.UNKNOWN, messages[0].status)
        assertEquals(VoipMessageStatus.FAILED, messages[1].status)
    }

    @Test
    fun emptyHistoryMapsEmpty() {
        val (conversations, byThread) = CarrierSmsHistoryMapper.mapHistory(emptyList())
        assertTrue(conversations.isEmpty())
        assertTrue(byThread.isEmpty())
    }

    @Test
    fun nonNanpAddressDigitsPreserved() {
        assertEquals(
            "442071234567",
            CarrierSmsHistoryMapper.canonicalAddressDigits("+44 20 7123 4567"),
        )
        assertEquals(
            "2125550101",
            CarrierSmsHistoryMapper.canonicalAddressDigits("+12125550101"),
        )
        assertEquals(
            "2125550101",
            CarrierSmsHistoryMapper.canonicalAddressDigits("12125550101"),
        )
    }

    @Test
    fun `a group is one thread in any member order and format`() {
        val rows = listOf("2125550101;+1 212-555-0102", "12125550102;2125550101", "2125550102, 2125550101", "2125550101")
            .mapIndexed { i, who ->
                CarrierSmsHistoryMapper.CarrierSmsRow(i + 1L, 1, who, "t$i", 1000L + i, CarrierSmsHistoryMapper.MESSAGE_TYPE_SENT, true)
            }
        val (_, threads) = CarrierSmsHistoryMapper.mapHistory(rows)
        assertEquals(listOf(1, 3), threads.values.map { it.size }.sorted())
        assertEquals(1, threads.getValue("carrier:1|2125550101").size)
    }

    @Test
    fun `single number keys are unchanged and every name or e-mail sender has its own`() {
        for ((address, key) in mapOf("+12125550101" to "2125550101", "72727" to "72727", "" to "", "Bank" to "bank", "Shop" to "shop", "a1@example.com" to "a1@example.com")) {
            assertEquals("carrier:4|$key", CarrierSmsHistoryMapper.carrierThreadKey(4, address))
        }
    }

    @Test
    fun `group conversations are flagged and single ones are not`() {
        val rows = listOf(
            row(1, address = "2125550101;2125550102", body = "group"),
            row(2, address = "+12125550103", body = "single"),
        )

        val (conversations, _) = CarrierSmsHistoryMapper.mapHistory(rows)

        val group = conversations.single { it.threadKey == "carrier:1|2125550101;2125550102" }
        val single = conversations.single { it.threadKey == "carrier:1|2125550103" }
        assertTrue(group.isGroup)
        assertEquals("2125550101;2125550102", group.remoteDisplayName)
        assertFalse(single.isGroup)
        assertEquals("+12125550103", single.remoteDisplayName)
    }

    @Test
    fun `group members without digits stay different people`() {
        assertEquals(
            "carrier:1|2125550101;ann@example.com",
            CarrierSmsHistoryMapper.carrierThreadKey(1, "Ann@example.com;2125550101"),
        )
    }
}
