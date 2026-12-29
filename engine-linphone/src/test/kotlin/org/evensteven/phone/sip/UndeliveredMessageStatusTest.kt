package org.evensteven.phone.sip

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.linphone.core.Reason

class UndeliveredMessageStatusTest {
    @Test
    fun timeoutIsUnconfirmedEvenWithAProtocolCode() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.UNKNOWN, ""),
            undeliveredMessage(408, Reason.None, "Request timeout"),
        )

    @Test
    fun noResponseWithoutCodeIsUnconfirmed() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.UNKNOWN, ""),
            undeliveredMessage(0, Reason.NoResponse, "No response"),
        )

    @Test
    fun stackTimeoutReasonWithoutCodeIsUnconfirmed() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.UNKNOWN, ""),
            undeliveredMessage(0, Reason.NotAnswered, ""),
        )

    @Test
    fun explicitRefusalUsesTheResponseCode() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.REJECTED, "SIP 403 Provider refused"),
            undeliveredMessage(403, Reason.NoResponse, "Provider refused"),
        )

    @Test
    fun localFailureWithoutAnAnswerCodeStaysFailed() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.FAILED, "Invalid target"),
            undeliveredMessage(0, Reason.NotAcceptable, "Invalid target"),
        )
}
