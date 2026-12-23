package org.evensteven.phone.messaging

import org.evensteven.phone.messaging.SipMessageOutcomePolicy.Outcome
import org.evensteven.phone.messaging.SipMessageOutcomePolicy.Update
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SipMessageOutcomePolicyTest {

    @Test
    fun acceptedFromSendingIsSent() {
        assertEquals(
            Update(VoipMessageStatus.SENT, ""),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.SENDING, Outcome.Accepted)
        )
    }

    @Test
    fun acceptedFromQueuedIsSent() {
        assertEquals(
            Update(VoipMessageStatus.SENT, ""),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.QUEUED, Outcome.Accepted)
        )
    }

    @Test
    fun failedFromSendingIsFailedWithDetail() {
        val detail = "  SIP/2.0 486 Busy Here  "

        assertEquals(
            Update(VoipMessageStatus.FAILED, detail),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.SENDING, Outcome.Failed(detail))
        )
    }

    @Test
    fun notConfirmedFromSendingIsUnknown() {
        assertEquals(
            Update(VoipMessageStatus.UNKNOWN, ""),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.SENDING, Outcome.NotConfirmed)
        )
    }

    @Test
    fun notConfirmedNeverProducesSent() {
        for (current in VoipMessageStatus.entries) {
            val update = SipMessageOutcomePolicy.decide(current, Outcome.NotConfirmed)
            assertTrue(
                "NotConfirmed from $current must never produce SENT, got $update",
                update?.status != VoipMessageStatus.SENT
            )
        }
    }

    @Test
    fun failedNeverProducesSent() {
        for (current in VoipMessageStatus.entries) {
            val update =
                SipMessageOutcomePolicy.decide(current, Outcome.Failed("SIP/2.0 500 Server Internal Error"))
            assertTrue(
                "Failed from $current must never produce SENT, got $update",
                update?.status != VoipMessageStatus.SENT
            )
        }
    }

    @Test
    fun lateAcceptedReconcilesUnknown() {
        assertEquals(
            Update(VoipMessageStatus.SENT, ""),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.UNKNOWN, Outcome.Accepted)
        )
    }

    @Test
    fun lateFailedReconcilesUnknownWithDetail() {
        val detail = "SIP/2.0 408 Request Timeout"

        assertEquals(
            Update(VoipMessageStatus.FAILED, detail),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.UNKNOWN, Outcome.Failed(detail))
        )
    }

    @Test
    fun settledSentIsNotOverwrittenByFailed() {
        assertNull(
            SipMessageOutcomePolicy.decide(
                VoipMessageStatus.SENT,
                Outcome.Failed("SIP/2.0 500 Server Internal Error")
            )
        )
    }

    @Test
    fun settledFailedIsNotOverwrittenByAccepted() {
        assertNull(
            SipMessageOutcomePolicy.decide(VoipMessageStatus.FAILED, Outcome.Accepted)
        )
    }

    @Test
    fun settledDeliveredIsNotOverwrittenByAnything() {
        val outcomes = listOf<Outcome>(
            Outcome.Accepted,
            Outcome.Failed("SIP/2.0 500 Server Internal Error"),
            Outcome.NotConfirmed
        )

        for (outcome in outcomes) {
            assertNull(
                "DELIVERED must not be overwritten by $outcome",
                SipMessageOutcomePolicy.decide(VoipMessageStatus.DELIVERED, outcome)
            )
        }
    }

    @Test
    fun duplicateAcceptedIsIgnored() {
        assertNull(
            SipMessageOutcomePolicy.decide(VoipMessageStatus.SENT, Outcome.Accepted)
        )
    }

    @Test
    fun receivedIsNeverChanged() {
        val outcomes = listOf<Outcome>(
            Outcome.Accepted,
            Outcome.Failed("SIP/2.0 500 Server Internal Error"),
            Outcome.NotConfirmed
        )

        for (outcome in outcomes) {
            assertNull(
                "RECEIVED must not be changed by $outcome",
                SipMessageOutcomePolicy.decide(VoipMessageStatus.RECEIVED, outcome)
            )
        }
    }

    @Test
    fun acceptedAfterUnknownClearsOldErrorDetail() {
        assertEquals(
            Update(VoipMessageStatus.SENT, ""),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.UNKNOWN, Outcome.Accepted)
        )
    }

    @Test
    fun refusedIsRejectedWithTheServersExactAnswer() {
        val detail = "SIP 488 Not Acceptable Here"
        for (open in listOf(VoipMessageStatus.QUEUED, VoipMessageStatus.SENDING, VoipMessageStatus.UNKNOWN)) {
            assertEquals(
                Update(VoipMessageStatus.REJECTED, detail),
                SipMessageOutcomePolicy.decide(open, Outcome.Refused(detail))
            )
        }
    }

    @Test
    fun settledRejectedIsNeverOverwritten() {
        for (late in listOf(Outcome.Accepted, Outcome.Failed("x"), Outcome.Refused("y"), Outcome.NotConfirmed)) {
            assertEquals(null, SipMessageOutcomePolicy.decide(VoipMessageStatus.REJECTED, late))
        }
    }
}
