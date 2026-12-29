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

    /** What the coordinator does with one engine verdict: a 408 is Refused (code > 0), no code is Failed. */
    private fun afterEngine(status: VoipMessageStatus, detail: String, current: VoipMessageStatus = VoipMessageStatus.SENDING) =
        SipMessageOutcomePolicy.decide(
            current,
            when (SipMessageOutcomePolicy.engineVerdict(status, detail)) {
                VoipMessageStatus.SENT -> Outcome.Accepted
                VoipMessageStatus.REJECTED -> Outcome.Refused(detail)
                else -> Outcome.NotConfirmed
            },
        )

    private val noAnswer = listOf(
        VoipMessageStatus.REJECTED to "SIP 408 Request Timeout",
        VoipMessageStatus.REJECTED to "SIP 503 IO error",
        VoipMessageStatus.FAILED to "",
        VoipMessageStatus.FAILED to "Request timeout",
    )

    @Test
    fun noAnswerAfterDispatchIsNotConfirmed() {
        for ((status, detail) in noAnswer) {
            assertEquals(detail, Update(VoipMessageStatus.UNKNOWN, ""), afterEngine(status, detail))
            assertNull(detail, afterEngine(status, detail, VoipMessageStatus.UNKNOWN))
        }
    }

    @Test
    fun serverRefusalsKeepTheirWords() {
        for (words in listOf("SIP 403 Forbidden by policy", "SIP 503 Service Unavailable", "SIP 480 408 is not our code", "SIP 603 Decline")) {
            assertEquals(Update(VoipMessageStatus.REJECTED, words), afterEngine(VoipMessageStatus.REJECTED, words))
            assertEquals(Update(VoipMessageStatus.REJECTED, words), afterEngine(VoipMessageStatus.REJECTED, words, VoipMessageStatus.UNKNOWN))
        }
    }

    @Test
    fun aLateAcceptedAnswerStillWins() {
        assertEquals(Update(VoipMessageStatus.SENT, ""), afterEngine(VoipMessageStatus.SENT, "", VoipMessageStatus.UNKNOWN))
    }

    @Test
    fun aSettledPiecesRowIsNotRewrittenByALaterFailure() {
        assertNull(SipMessageOutcomePolicy.decidePieces(VoipMessageStatus.SENT, VoipMessageStatus.FAILED, "0 of 3 sent"))
    }

    @Test
    fun piecesKeepTheirCountAndALateRefusalReachesAnUnconfirmedRow() {
        assertEquals(
            Update(VoipMessageStatus.FAILED, "2 of 4 sent"),
            SipMessageOutcomePolicy.decidePieces(VoipMessageStatus.SENDING, VoipMessageStatus.FAILED, "2 of 4 sent"),
        )
        val words = "1 of 4 sent — SIP 403 Forbidden"
        assertEquals(
            Update(VoipMessageStatus.REJECTED, words),
            SipMessageOutcomePolicy.decidePieces(VoipMessageStatus.UNKNOWN, VoipMessageStatus.REJECTED, words),
        )
    }

    @Test
    fun lateAcceptedAnswerStillWinsFromUnknown() {
        assertEquals(
            Update(VoipMessageStatus.SENT, ""),
            SipMessageOutcomePolicy.decide(VoipMessageStatus.UNKNOWN, Outcome.Accepted),
        )
    }

    @Test
    fun noAnswerDoesNotRewriteAlreadySettledRows() {
        assertNull(afterEngine(VoipMessageStatus.REJECTED, "SIP 408 Request Timeout", VoipMessageStatus.DELIVERED))
    }

    @Test
    fun `restart fails a text with unsent pieces and keeps its count`() {
        val id = SipMessageOutcomePolicy.PIECES_ROW_PREFIX + "x"
        fun after(rowId: String, s: VoipMessageStatus) = SipMessageOutcomePolicy.afterRestart(rowId, s, "2 of 5 sent")
        assertEquals(SipMessageOutcomePolicy.Update(VoipMessageStatus.FAILED, "2 of 5 sent"), after(id, VoipMessageStatus.QUEUED))
        assertEquals(SipMessageOutcomePolicy.Update(VoipMessageStatus.UNKNOWN, "2 of 5 sent"), after(id, VoipMessageStatus.SENDING))
        assertEquals(SipMessageOutcomePolicy.Update(VoipMessageStatus.UNKNOWN, ""), after("plain", VoipMessageStatus.QUEUED))
        assertEquals(null, after(id, VoipMessageStatus.SENT))
    }

    @Test
    fun `pieces progress never changes a settled row`() {
        val d = { current: VoipMessageStatus, next: VoipMessageStatus, detail: String ->
            SipMessageOutcomePolicy.decidePieces(current, next, detail)
        }
        assertEquals(VoipMessageStatus.SENDING, d(VoipMessageStatus.QUEUED, VoipMessageStatus.SENDING, "k")?.status)
        assertEquals(VoipMessageStatus.SENT, d(VoipMessageStatus.UNKNOWN, VoipMessageStatus.SENT, "")?.status)
        assertEquals(null, d(VoipMessageStatus.UNKNOWN, VoipMessageStatus.SENDING, "k"))
        assertEquals(null, d(VoipMessageStatus.FAILED, VoipMessageStatus.SENT, ""))
        assertEquals(null, d(VoipMessageStatus.SENT, VoipMessageStatus.FAILED, "k"))
    }
}
