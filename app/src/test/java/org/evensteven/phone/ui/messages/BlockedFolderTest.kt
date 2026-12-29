package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.mergeBlockedMessages

import org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection.INCOMING
import org.evensteven.phone.model.VoipMessageStatus.RECEIVED
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS
import org.evensteven.phone.model.VoipMessageTransport.SIP_SIMPLE
import org.evensteven.phone.model.VoipMessageTransport.VOIP_SMS_GATEWAY
import org.junit.Assert.assertEquals
import org.junit.Test

class BlockedFolderTest {
    private fun message(id: String, time: Long, transport: VoipMessageTransport) =
        VoipMessage(id, BLOCKED_THREAD_KEY, "line", "5550100", "Sender", id, INCOMING, RECEIVED, transport, time, isRead = true)

    private fun summary(message: VoipMessage) = VoipConversation(
        message.threadKey, message.accountId, message.remoteAddress, message.remoteDisplayName,
        message.body, message.timestampMs, 0, message.transport, message.id,
    )

    @Test fun internetFolderIsVisibleWithoutCarrierRowsAndOrdinaryConversationSurvives() {
        val sip = message("sip-1", 60, SIP_SIMPLE)
        val ordinary = summary(sip).copy(threadKey = "ordinary", unreadCount = 1)
        val rows = listOf(ordinary, summary(sip)).withSingleBlockedFolder("Blocked")
        assertEquals(listOf("ordinary", BLOCKED_THREAD_KEY), rows.map { it.threadKey })
        assertEquals(ordinary, rows.first())
        assertEquals("Blocked", rows.last().remoteDisplayName)
        assertEquals("5550100 · sip-1", rows.last().lastMessagePreview)
        val folderItem = rows.last().toThreadListItemUi(null, RegistrationKind.UNREGISTERED)
        assertEquals("Blocked", folderItem.title)
        assertEquals(ThreadReadState.READ, folderItem.readState)
        assertEquals(0, folderItem.unreadCount)
        assertEquals(listOf(sip), mergeBlockedMessages(emptyList(), listOf(sip)))
    }

    @Test fun losingRoleOrConsentHidesPreviouslyLoadedSimRowsButKeepsInternetRows() {
        val sim = message("blocked:5", 1, CARRIER_SMS)
        val sip = message("sip-2", 2, SIP_SIMPLE)
        val cached = listOf(sim)
        fun visible(roleHeld: Boolean, textsAgreed: Boolean) = mergeBlockedMessages(
            blockedCarrierRowsForDisplay(cached, roleHeld, textsAgreed),
            listOf(sip),
        )
        assertEquals(listOf(sim, sip), visible(true, true))
        assertEquals(listOf(sip), visible(false, true))
        assertEquals(listOf(sip), visible(true, false))
        assertEquals(listOf(sip), visible(false, false))
    }

    @Test fun firstByMergedSequenceOwnsTheOnlyPreviewEvenAfterClockChanges() {
        val newest = summary(message("mms:3:4", 5, CARRIER_SMS))
        val older = summary(message("provider-picture", 100, VOIP_SMS_GATEWAY))
        for (folders in listOf(listOf(newest, older), listOf(older, newest))) {
            val only = folders.withSingleBlockedFolder("Blocked").single()
            assertEquals(folders.first().lastMessageId, only.lastMessageId)
            assertEquals(folders.first().transport, only.transport)
        }
    }

    @Test fun mixedFolderKeepsPicturesAndStoreInsertionOrderAcrossClockChanges() {
        val sms = message("blocked:1", 50, CARRIER_SMS)
        val mms = message("mms:3:4", 10, CARRIER_SMS)
        val sip = message("sip-1", 25, SIP_SIMPLE)
        val picture = message("provider-picture", 70, VOIP_SMS_GATEWAY)
        assertEquals(listOf(sip, sms, mms, picture), mergeBlockedMessages(listOf(sms, mms), listOf(sip, picture)))
        assertEquals(listOf(sms, mms), mergeBlockedMessages(listOf(sms, mms), emptyList()))
    }
}
