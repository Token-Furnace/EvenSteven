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

    /** The engine reports a 408 as Refused (code > 0) and a send without any code as Failed. */
    private fun afterResult(outcome: Outcome, atHandoff: Boolean, now: Boolean, current: VoipMessageStatus = VoipMessageStatus.SENDING) =
        SipMessageOutcomePolicy.decideOffline(current, outcome, offlineAtHandoff = atHandoff, offlineNow = now)

    private val timeout = "SIP 408 Request Timeout"

    @Test
    fun offlineAtHandoffAndNowSaysNotSent() {
        assertEquals(Update(VoipMessageStatus.FAILED, ProviderSendAttempts.OFFLINE_408), afterResult(Outcome.Refused(timeout), true, true))
        assertEquals(Update(VoipMessageStatus.FAILED, ProviderSendAttempts.OFFLINE), afterResult(Outcome.Failed(""), true, true))
        assertEquals(Update(VoipMessageStatus.FAILED, ProviderSendAttempts.OFFLINE), afterResult(Outcome.Refused("SIP 503 IO error"), true, true))
    }

    @Test
    fun networkLostAfterHandoffIsNotConfirmedNeverNotSent() {
        for (o in listOf(Outcome.Refused(timeout), Outcome.Failed(""), Outcome.Refused("SIP 503 IO error"))) {
            assertEquals(o.toString(), Update(VoipMessageStatus.UNKNOWN, ""), afterResult(o, false, true))
        }
    }

    @Test
    fun onlineResultKeepsTodaysOutcome() {
        for (atHandoff in listOf(true, false)) {
            assertEquals(Update(VoipMessageStatus.REJECTED, timeout), afterResult(Outcome.Refused(timeout), atHandoff, false))
            assertEquals(Update(VoipMessageStatus.FAILED, ""), afterResult(Outcome.Failed(""), atHandoff, false))
        }
    }

    @Test
    fun serverWordsAreNeverReplacedByTheOfflineText() {
        for (words in listOf("SIP 403 Forbidden by policy", "SIP 503 Service Unavailable", "SIP 480 408 is not our code")) {
            for (atHandoff in listOf(true, false)) {
                assertEquals(Update(VoipMessageStatus.REJECTED, words), afterResult(Outcome.Refused(words), atHandoff, true))
            }
        }
    }

    @Test
    fun deadlineWithoutAnswerNeverClaimsNotSent() {
        for (atHandoff in listOf(true, false)) {
            assertEquals(Update(VoipMessageStatus.UNKNOWN, ""), afterResult(Outcome.NotConfirmed, atHandoff, true))
        }
    }

    @Test
    fun aLateAcceptedAnswerWinsWhateverTheNetworkDid() {
        assertEquals(Update(VoipMessageStatus.SENT, ""), afterResult(Outcome.Accepted, true, true, VoipMessageStatus.UNKNOWN))
        assertEquals(Update(VoipMessageStatus.SENT, ""), afterResult(Outcome.Accepted, false, true))
    }

    @Test
    fun aSettledPiecesRowIsNotRewrittenByTheOfflineVerdict() {
        assertNull(SipMessageOutcomePolicy.decidePieces(VoipMessageStatus.SENT, VoipMessageStatus.FAILED, "0 of 3 sent", offlineConfirmed = true, piecesSent = 0))
    }

    @Test
    fun offlinePiecesAtZeroUseOfflineVerdictButKeepPartialCount() {
        assertEquals(
            Update(VoipMessageStatus.FAILED, ProviderSendAttempts.OFFLINE_408),
            SipMessageOutcomePolicy.decidePieces(
                VoipMessageStatus.SENDING,
                VoipMessageStatus.FAILED,
                "0 of 4 sent — SIP 408 Request Timeout",
                offlineConfirmed = true,
                piecesSent = 0,
            ),
        )
        assertEquals(
            Update(VoipMessageStatus.FAILED, "2 of 4 sent — SIP 408 Request Timeout"),
            SipMessageOutcomePolicy.decidePieces(
                VoipMessageStatus.SENDING,
                VoipMessageStatus.FAILED,
                "2 of 4 sent — SIP 408 Request Timeout",
                offlineConfirmed = true,
                piecesSent = 2,
            ),
        )
    }

    @Test
    fun offlinePiecesAtZeroWithout408UseOfflineVerdict() {
        assertEquals(
            Update(VoipMessageStatus.FAILED, ProviderSendAttempts.OFFLINE),
            SipMessageOutcomePolicy.decidePieces(
                VoipMessageStatus.QUEUED,
                VoipMessageStatus.FAILED,
                "0 of 3 sent",
                offlineConfirmed = true,
                piecesSent = 0,
            ),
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
    fun offlineDoesNotRewriteAlreadySettledRows() {
        assertNull(
            SipMessageOutcomePolicy.decideOffline(
                VoipMessageStatus.DELIVERED,
                Outcome.Refused("SIP 408 Request Timeout"),
                offlineAtHandoff = true,
                offlineNow = true,
            )
        )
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
