package org.evensteven.phone.sip

import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class UndeliveredMessageStatusTest {
    @Test
    fun timeoutIsUnconfirmedEvenWithAProtocolCode() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.UNKNOWN, ""),
            undeliveredMessage(408, "None", "Request timeout"),
        )

    @Test
    fun noResponseWithoutCodeIsUnconfirmed() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.UNKNOWN, ""),
            undeliveredMessage(0, "NoResponse", "No response"),
        )

    @Test
    fun stackTimeoutReasonWithoutCodeIsUnconfirmed() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.UNKNOWN, ""),
            undeliveredMessage(0, "NotAnswered", ""),
        )

    @Test
    fun explicitRefusalUsesTheResponseCode() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.REJECTED, "SIP 403 Provider refused"),
            undeliveredMessage(403, "NoResponse", "Provider refused"),
        )

    @Test
    fun localFailureWithoutAnAnswerCodeStaysFailed() =
        assertEquals(
            UndeliveredMessage(VoipMessageStatus.FAILED, "Invalid target"),
            undeliveredMessage(0, "NotAcceptable", "Invalid target"),
        )
}
