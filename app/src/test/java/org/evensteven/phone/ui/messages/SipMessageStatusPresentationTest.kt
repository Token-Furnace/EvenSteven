package org.evensteven.phone.ui.messages

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NETLOSS-5: a SIP MESSAGE has no delivery receipt. A 2xx final response only
 * proves the SIP server accepted it; the server's own routing can still fail
 * afterwards (PBX-MSG21: 202 Accepted, then Dial(Message) died and the
 * recipient never got it). The bubble must therefore present an accepted SIP
 * MESSAGE as "Not confirmed" (UNKNOWN) - never as the green Sent check - and
 * must never offer a resend for it.
 */
class SipMessageStatusPresentationTest {

    private fun message(
        status: VoipMessageStatus,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        direction: VoipMessageDirection = VoipMessageDirection.OUTGOING,
    ) = VoipMessage(
        id = "m1",
        threadKey = "thread-1",
        accountId = "sip:lab@pbx.example",
        remoteAddress = "6170@pbx.example",
        remoteDisplayName = "6170",
        body = "probe",
        direction = direction,
        status = status,
        transport = transport,
        timestampMs = 1L,
    )

    @Test
    fun sipMessageAcceptedByServerIsPresentedAsNotConfirmed() {
        val item = message(VoipMessageStatus.SENT).toMessageItemUi("stable-1")
        assertEquals(MessageStatusKind.UNKNOWN, item.status)
        assertFalse(
            "an accepted-but-unconfirmed SIP MESSAGE must not show the Sent check",
            item.showSentIndicator,
        )
        assertFalse(
            "an unconfirmed SIP MESSAGE must never offer a verbatim resend",
            item.canRetry,
        )
    }

    @Test
    fun sipTimeoutIsNotConfirmedWithoutRetry() {
        val item = message(VoipMessageStatus.UNKNOWN).toMessageItemUi("timeout")
        assertEquals(MessageStatusKind.UNKNOWN, item.status)
        assertFalse(item.canRetry)
    }

    @Test
    fun sipMessageFinalFailureStaysFailedAndRetryable() {
        val item = message(VoipMessageStatus.FAILED).toMessageItemUi("stable-2")
        assertEquals(MessageStatusKind.FAILED, item.status)
        assertTrue(item.canRetry)
    }

    @Test
    fun sipMessageDeliveryReceiptStaysDelivered() {
        val item = message(VoipMessageStatus.DELIVERED).toMessageItemUi("stable-3")
        assertEquals(MessageStatusKind.DELIVERED, item.status)
        assertTrue(item.showSentIndicator)
    }

    @Test
    fun carrierSmsSentIsUnchanged() {
        val item = message(
            VoipMessageStatus.SENT,
            transport = VoipMessageTransport.CARRIER_SMS,
        ).toMessageItemUi("stable-4")
        assertEquals(MessageStatusKind.SENT, item.status)
    }

    @Test
    fun providerGatewaySentIsUnchanged() {
        val item = message(
            VoipMessageStatus.SENT,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
        ).toMessageItemUi("stable-5")
        assertEquals(MessageStatusKind.SENT, item.status)
    }

    @Test
    fun incomingSipMessageIsUnchanged() {
        val item = message(
            VoipMessageStatus.RECEIVED,
            direction = VoipMessageDirection.INCOMING,
        ).toMessageItemUi("stable-6")
        assertEquals(MessageStatusKind.RECEIVED, item.status)
    }
}
