package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1624: VoipConversation carries the latest message's status and direction
 * so the thread list can mark a failed/rejected outgoing text when the user
 * is away from the conversation. Additive and defaulted.
 */
class VoipConversationStatusDirectionTest {

    @Test
    fun defaultsAreUnknownAndIncoming() {
        val c = VoipConversation(
            threadKey = "t", accountId = "a", remoteAddress = "p",
            remoteDisplayName = "P", lastMessagePreview = "hi",
            lastTimestampMs = 1L, unreadCount = 0,
            transport = VoipMessageTransport.SIP_SIMPLE,
        )
        assertEquals(VoipMessageStatus.UNKNOWN, c.lastMessageStatus)
        assertEquals(VoipMessageDirection.INCOMING, c.lastMessageDirection)
    }

    @Test
    fun failedOutgoingIsRecorded() {
        val c = VoipConversation(
            threadKey = "t", accountId = "a", remoteAddress = "p",
            remoteDisplayName = "P", lastMessagePreview = "retry me",
            lastTimestampMs = 1L, unreadCount = 0,
            transport = VoipMessageTransport.SIP_SIMPLE,
            lastMessageStatus = VoipMessageStatus.FAILED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(VoipMessageStatus.FAILED, c.lastMessageStatus)
        assertEquals(VoipMessageDirection.OUTGOING, c.lastMessageDirection)
    }

    @Test
    fun rejectedVoipMsGatewayIsRecorded() {
        val c = VoipConversation(
            threadKey = "t", accountId = "a", remoteAddress = "p",
            remoteDisplayName = "P", lastMessagePreview = "refused",
            lastTimestampMs = 1L, unreadCount = 0,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
            lastMessageStatus = VoipMessageStatus.REJECTED,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(VoipMessageStatus.REJECTED, c.lastMessageStatus)
        assertEquals(VoipMessageDirection.OUTGOING, c.lastMessageDirection)
    }

    @Test
    fun incomingReceivedIsNotAFailedMark() {
        val c = VoipConversation(
            threadKey = "t", accountId = "a", remoteAddress = "p",
            remoteDisplayName = "P", lastMessagePreview = "hello",
            lastTimestampMs = 1L, unreadCount = 1,
            transport = VoipMessageTransport.SIP_SIMPLE,
            lastMessageStatus = VoipMessageStatus.RECEIVED,
            lastMessageDirection = VoipMessageDirection.INCOMING,
        )
        assertEquals(VoipMessageStatus.RECEIVED, c.lastMessageStatus)
        assertEquals(VoipMessageDirection.INCOMING, c.lastMessageDirection)
    }

    @Test
    fun sentVoipMsGatewayIsNotFailed() {
        val c = VoipConversation(
            threadKey = "t", accountId = "a", remoteAddress = "p",
            remoteDisplayName = "P", lastMessagePreview = "sent",
            lastTimestampMs = 1L, unreadCount = 0,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
            lastMessageStatus = VoipMessageStatus.SENT,
            lastMessageDirection = VoipMessageDirection.OUTGOING,
        )
        assertEquals(VoipMessageStatus.SENT, c.lastMessageStatus)
        assertEquals(VoipMessageDirection.OUTGOING, c.lastMessageDirection)
    }
}
