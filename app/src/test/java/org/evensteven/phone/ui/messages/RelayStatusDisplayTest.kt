package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.ProviderFetch
import org.evensteven.phone.messaging.ProviderIncoming
import org.evensteven.phone.messaging.ProviderMediaRef
import org.evensteven.phone.messaging.ProviderMessagePort
import org.evensteven.phone.messaging.ProviderMessageStore
import org.evensteven.phone.messaging.ProviderMessageSync
import org.evensteven.phone.messaging.ProviderOutgoing
import org.evensteven.phone.messaging.ProviderSendOutcome
import org.evensteven.phone.messaging.RelayMessageJson
import org.evensteven.phone.messaging.VoipMessageFactory
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every status the relay reports, from its JSON to what the bubble of a sent message shows. */
class RelayStatusDisplayTest {
    private var row: VoipMessage = VoipMessageFactory.outgoing(
        accountId = "a", remoteAddress = "2265550199", remoteDisplayName = "", body = "hi", status = VoipMessageStatus.SENT,
        transport = VoipMessageTransport.VOIP_SMS_GATEWAY, externalId = "relay-out:1", timestampMs = 1L, newId = { "new" },
    )

    private val store = object : ProviderMessageStore {
        override fun cursor() = ""
        override fun saveCursor(cursor: String) = Unit
        override fun historyDone() = true
        override fun markHistoryDone() = Unit
        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean) = false
        override fun status(clientRef: String) = row.status
        override fun setStatus(clientRef: String, status: VoipMessageStatus) = setStatus(clientRef, status, "")
        override fun setStatus(clientRef: String, status: VoipMessageStatus, reason: String) {
            row = row.copy(status = status, errorDetail = reason)
        }
        override fun unanswered() = emptyList<ProviderOutgoing>()
        override fun missingMedia() = emptyList<ProviderMediaRef>()
        override fun saveMedia(ref: String, bytes: ByteArray) = Unit
    }

    private fun shown(status: String): Triple<MessageStatusKind, String?, Boolean> {
        val json = """{"messages": [], "statuses": [{"ref": "relay-out:1", $status}], "cursor": "a-1", "more": false}"""
        val port = object : ProviderMessagePort {
            override fun fetch(cursor: String): ProviderFetch = RelayMessageJson.page(json)
            override fun media(ref: String): ByteArray? = null
            override fun send(message: ProviderOutgoing) = ProviderSendOutcome.NoAnswer
        }
        ProviderMessageSync(port, store).run()
        val item = row.toMessageItemUi("k")
        return Triple(item.status, item.visibleErrorDetail, item.canRetry)
    }

    @Test
    fun `each relay status is visible and only a final failure offers a retry`() {
        assertEquals(Triple(MessageStatusKind.SENT, null, false), shown(""""status": "accepted""""))
        assertEquals(Triple(MessageStatusKind.UNKNOWN, "undelivered", false), shown(""""status": "unknown", "reason": "undelivered""""))
        assertEquals(Triple(MessageStatusKind.FAILED, "undelivered", true), shown(""""status": "refused", "reason": "undelivered""""))
        assertEquals(Triple(MessageStatusKind.DELIVERED, null, false), shown(""""status": "delivered""""))
    }
}
