package org.evensteven.phone.ui.messages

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
            lastMessageId = "last-outgoing",
            lastMessageStatus = lastMessageStatus,
            lastMessageDirection = lastMessageDirection,
        ).toThreadListItemUi(
            accountLabel = "SIP",
            registrationKind = RegistrationKind.REGISTERED,
        )

    @Test
    fun failedOutgoingSipShowsFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals("last-outgoing", item.lastMessageId)
        assertEquals(MessageStatusKind.FAILED, item.lastMessageStatusKind)
    }

    @Test
    fun rejectedOutgoingSipShowsRejectedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.REJECTED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(MessageStatusKind.REJECTED, item.lastMessageStatusKind)
    }

    @Test
    fun failedOutgoingVoipMsShowsFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        )
        assertEquals(MessageStatusKind.FAILED, item.lastMessageStatusKind)
    }

    @Test
    fun rejectedOutgoingVoipMsShowsRejectedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.REJECTED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        )
        assertEquals(MessageStatusKind.REJECTED, item.lastMessageStatusKind)
    }

    @Test
    fun sipServerAcceptanceShowsNotConfirmed() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.SENT,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(MessageStatusKind.UNKNOWN, item.lastMessageStatusKind)
    }

    @Test
    fun sentVoipMsIsNotFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.SENT,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        )
        assertNull(item.lastMessageStatusKind)
    }

    @Test
    fun deliveredIsNotFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.DELIVERED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertNull(item.lastMessageStatusKind)
    }

    @Test
    fun unknownOutgoingShowsNotConfirmed() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.UNKNOWN,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(MessageStatusKind.UNKNOWN, item.lastMessageStatusKind)
    }

    @Test
    fun incomingReceivedIsNotFailedMark() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.RECEIVED,
            lastMessageDirection = VoipMessageDirection.INCOMING,
        )
        assertNull(item.lastMessageStatusKind)
    }

    @Test
    fun carrierStatusIsHandledSeparately() {
        val item = conversation(
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
            transport = VoipMessageTransport.CARRIER_SMS,
        )
        assertNull(item.lastMessageStatusKind)
    }

    @Test
    fun defaultConversationHasNoFailedMark() {
        val item = conversation()
        assertNull(item.lastMessageStatusKind)
    }
}
