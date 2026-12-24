package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 repair F residual: the Blocked folder view state (thread list row +
 * message rows) surfaces SIP blocked entries with their correct sender and
 * body for both accounts. Pure mapping dump, made-up 555 fixtures only.
 */
class SipBlockedFolderMappingTest {

    private val sipBlocked = "sip:blocked"

    @Test
    fun blockedFolderRowDumpShowsSenderAndBody() {
        val row = VoipConversation(
            threadKey = sipBlocked,
            accountId = sipBlocked,
            remoteAddress = "5551001",
            remoteDisplayName = "Blocked",
            lastMessagePreview = "5551001 · fixture blocked body alpha",
            lastTimestampMs = 1_800_000_000_000L,
            unreadCount = 0,
            transport = VoipMessageTransport.SIP_SIMPLE,
            lastMessageId = "row-a1",
        )
        val items = listOf(row).toThreadListItems(emptyList(), emptyMap())
        val dump = items.joinToString("|") { "${it.title}|${it.preview}|${it.remoteAddress}" }
        assertTrue("Blocked folder row shows the Blocked label", dump.contains("Blocked"))
        assertTrue("sender visible", dump.contains("5551001"))
        assertTrue("body visible", dump.contains("fixture blocked body alpha"))
    }

    @Test
    fun blockedMessageRowsDumpCorrectSenderBothAccounts() {
        val alpha = VoipMessage(
            id = "row-a1", threadKey = sipBlocked, accountId = "acc1",
            remoteAddress = "5551001", remoteDisplayName = "5551001",
            body = "fixture blocked body alpha", direction = VoipMessageDirection.INCOMING,
            status = VoipMessageStatus.RECEIVED, transport = VoipMessageTransport.SIP_SIMPLE,
            timestampMs = 1_800_000_000_000L, isRead = true,
        )
        val beta = VoipMessage(
            id = "row-b1", threadKey = sipBlocked, accountId = "acc2",
            remoteAddress = "5551002", remoteDisplayName = "5551002",
            body = "fixture blocked body beta", direction = VoipMessageDirection.INCOMING,
            status = VoipMessageStatus.RECEIVED, transport = VoipMessageTransport.SIP_SIMPLE,
            timestampMs = 1_800_000_000_001L, isRead = true,
        )
        val dump = listOf(alpha, beta).joinToString("|") {
            val item = it.toMessageItemUi(it.id)
            "${item.accountId}:${item.remoteAddress}:${item.body}"
        }
        assertTrue(dump.contains("acc1:5551001:fixture blocked body alpha"))
        assertTrue(dump.contains("acc2:5551002:fixture blocked body beta"))
    }
}
