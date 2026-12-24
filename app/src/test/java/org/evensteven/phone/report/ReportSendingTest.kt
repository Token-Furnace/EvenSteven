package org.evensteven.phone.report

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.evensteven.phone.report.ReportOutcome.Accepted
import org.evensteven.phone.report.ReportOutcome.Failed
import org.evensteven.phone.report.ReportOutcome.Reason.NO_CONNECTION
import org.evensteven.phone.report.ReportOutcome.Reason.REFUSED
import org.evensteven.phone.report.ReportOutcome.Unknown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReportSendingTest {

    private val sending = ReportSending(CoroutineScope(Dispatchers.Unconfined))
    private val sent = mutableListOf<String>()

    private fun send(text: String, outcome: ReportOutcome, earlier: ReportAttempt? = sending.attempt.value): ReportOutcome? {
        sending.send(text, null, earlier) { t, _ -> sent += t; outcome }
        return sending.attempt.value?.outcome
    }

    @Test
    fun nothingHappensBeforeTheFirstTap() = assertNull(sending.attempt.value)

    @Test
    fun anAnswerLostWithTheProcessStaysUnknownWhenTheRetryFails() {
        assertEquals(Unknown(REFUSED), send("a", Failed(REFUSED), ReportAttempt("a", Unknown(NO_CONNECTION))))
    }

    @Test
    fun anotherReportInBetweenDoesNotMakeAnUnknownOneNotStored() {
        send("a", Unknown(NO_CONNECTION))
        send("b", Accepted("ES-00000000"))
        assertEquals(Unknown(REFUSED), send("a", Failed(REFUSED)))
    }

    @Test
    fun aFailedRetryDoesNotClaimThatTheFirstTryWasNotStored() {
        send("a", Unknown(NO_CONNECTION))
        assertEquals(Unknown(REFUSED), send("a", Failed(REFUSED)))
        assertEquals(Accepted("ES-00000000"), send("a", Accepted("ES-00000000")))
        assertEquals(Failed(REFUSED), send("b", Failed(REFUSED)))
    }

    @Test
    fun tapsWhileSendingAndAfterTheReceiptDoNothing() {
        sending.send("a", null, null) { t, _ ->
            sent += t
            assertNull(send("a", Failed(REFUSED)))
            assertNull(send("b", Failed(REFUSED)))
            Accepted("ES-00000000")
        }
        send("a", Failed(REFUSED))
        assertEquals(1, sent.size)
        assertEquals(Accepted("ES-00000000"), sending.attempt.value?.outcome)
    }

    @Test
    fun anUnexpectedErrorEndsAsUnknown() {
        sending.send("a", null, null) { _, _ -> error("bug") }
        assertEquals(Unknown(REFUSED), sending.attempt.value?.outcome)
    }

    @Test
    fun changingTheEmailCountsAsANewReport() {
        send("a", Accepted("ES-00000000"))
        // Same text with a new e-mail is a new report: the accepted attempt no longer matches.
        sending.send("a", "x@y.z", ReportAttempt("a", Accepted("ES-00000000"), null)) { _, _ -> Accepted("ES-11111111") }
        assertEquals(Accepted("ES-11111111"), sending.attempt.value?.outcome)
        assertEquals("x@y.z", sending.attempt.value?.email)
    }

    @Test
    fun theSameEmailKeepsTheOldReceipt() {
        send("a", Accepted("ES-00000000"))
        sending.send("a", null, ReportAttempt("a", Accepted("ES-00000000"), null)) { _, _ -> Accepted("ES-22222222") }
        assertEquals(Accepted("ES-00000000"), sending.attempt.value?.outcome)
    }
}
