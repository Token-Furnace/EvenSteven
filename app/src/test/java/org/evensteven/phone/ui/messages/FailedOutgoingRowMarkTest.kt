package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.EarlierSend
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #1624: the thread-list row marks a failed/rejected latest outgoing message
 * so a user away from the conversation sees the text did not leave.
 * SIP_SIMPLE SENT demotes to UNKNOWN on the bubble path but is never a
 * failed mark on the row. VoIP.ms SENT is a real send, not a failure.
 */
class FailedOutgoingRowMarkTest {

    private fun conversation(
        lastMessageStatus: VoipMessageStatus = VoipMessageStatus.UNKNOWN,
        lastMessageDirection: VoipMessageDirection = VoipMessageDirection.INCOMING,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        earlierSend: EarlierSend? = null,
    ): ThreadListItemUi =
        VoipConversation(
            threadKey = "t1",
            accountId = "acc",
            remoteAddress = "peer",
            remoteDisplayName = "Peer",
            lastMessagePreview = "preview",
            lastTimestampMs = 1_000L,
            unreadCount = 0,
            transport = transport,
            lastMessageId = if (lastMessageDirection == VoipMessageDirection.INCOMING) "incoming" else "last-outgoing",
            earlierSend = earlierSend,
            lastMessageStatus = lastMessageStatus,
            lastMessageDirection = lastMessageDirection,
        ).toThreadListItemUi(
            accountLabel = "SIP",
            registrationKind = RegistrationKind.REGISTERED,
        )

    @Test
    fun incomingPreviewKeepsAnEarlierSendMarkAndItsOwnIdentity() {
        for (transport in listOf(VoipMessageTransport.SIP_SIMPLE, VoipMessageTransport.VOIP_SMS_GATEWAY)) {
            for ((status, expected) in listOf(
                VoipMessageStatus.FAILED to MessageStatusKind.FAILED,
                VoipMessageStatus.REJECTED to MessageStatusKind.REJECTED,
                VoipMessageStatus.UNKNOWN to MessageStatusKind.UNKNOWN,
            )) {
                val item = conversation(
                    lastMessageStatus = VoipMessageStatus.RECEIVED,
                    transport = transport,
                    earlierSend = EarlierSend("send", status, transport),
                )
                assertEquals("incoming", item.lastMessageId)
                assertEquals("preview", item.preview)
                assertEquals(SendMark("send", expected), item.sendMark)
            }
        }
    }

    @Test
    fun earlierSendUsesItsOwnTransportAndClearsWhenDelivered() {
        val send = EarlierSend("send", VoipMessageStatus.SENT, VoipMessageTransport.SIP_SIMPLE)
        assertEquals(MessageStatusKind.UNKNOWN, conversation(earlierSend = send).sendMark?.status)
        assertNull(conversation(earlierSend = send.copy(transport = VoipMessageTransport.VOIP_SMS_GATEWAY)).sendMark)
        assertNull(conversation(earlierSend = send.copy(status = VoipMessageStatus.DELIVERED)).sendMark)
    }

    @Test
    fun failedOutgoingSipShowsFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals("last-outgoing", item.lastMessageId)
        assertEquals(MessageStatusKind.FAILED, item.sendMark?.status)
    }

    @Test
    fun rejectedOutgoingSipShowsRejectedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.REJECTED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(MessageStatusKind.REJECTED, item.sendMark?.status)
    }

    @Test
    fun failedOutgoingVoipMsShowsFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        )
        assertEquals(MessageStatusKind.FAILED, item.sendMark?.status)
    }

    @Test
    fun rejectedOutgoingVoipMsShowsRejectedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.REJECTED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        )
        assertEquals(MessageStatusKind.REJECTED, item.sendMark?.status)
    }

    @Test
    fun sipServerAcceptanceShowsNotConfirmed() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.SENT,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(MessageStatusKind.UNKNOWN, item.sendMark?.status)
    }

    @Test
    fun sentVoipMsIsNotFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.SENT,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        )
        assertNull(item.sendMark?.status)
    }

    @Test
    fun deliveredIsNotFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.DELIVERED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertNull(item.sendMark?.status)
    }

    @Test
    fun unknownOutgoingShowsNotConfirmed() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.UNKNOWN,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(MessageStatusKind.UNKNOWN, item.sendMark?.status)
    }

    @Test
    fun incomingReceivedIsNotFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.RECEIVED,
            lastMessageDirection = VoipMessageDirection.INCOMING,
        )
        assertNull(item.sendMark?.status)
    }

    @Test
    fun carrierStatusIsHandledSeparately() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.CARRIER_SMS,
        )
        assertNull(item.sendMark?.status)
    }

    @Test
    fun defaultConversationHasNoFailedMark() {
        val item = conversation()
        assertNull(item.sendMark?.status)
    }
}
