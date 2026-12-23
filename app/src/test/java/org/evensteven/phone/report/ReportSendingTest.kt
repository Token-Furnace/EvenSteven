package org.evensteven.phone.report

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.evensteven.phone.report.ReportOutcome.Accepted
import org.evensteven.phone.report.ReportOutcome.Failed
import org.evensteven.phone.report.ReportOutcome.Reason.NO_CONNECTION
import org.evensteven.phone.report.ReportOutcome.Reason.REFUSED
import org.evensteven.phone.report.ReportOutcome.Unknown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReportSendingTest {

    private val sending = ReportSending(CoroutineScope(Dispatchers.Unconfined))
    private val ids = mutableListOf<String>()

    private fun send(text: String, outcome: ReportOutcome, earlier: ReportAttempt? = sending.attempt.value): ReportOutcome? {
        sending.send(text, earlier) { id, _ -> ids += id; outcome }
        return sending.attempt.value?.outcome
    }

    @Test
    fun nothingHappensBeforeTheFirstTap() = assertNull(sending.attempt.value)

    @Test
    fun aRetryKeepsTheIdAndAChangedTextGetsANewOne() {
        send("a", Unknown(NO_CONNECTION))
        send("a", Failed(REFUSED))
        send("b", Accepted("ES-00000000"))
        assertEquals(ids[0], ids[1])
        assertNotEquals(ids[1], ids[2])
    }

    @Test
    fun theIdRestoredAfterALostProcessIsUsedAgain() {
        send("a", Accepted("ES-00000000"), ReportAttempt("saved-id", "a", Unknown(NO_CONNECTION)))
        assertEquals(listOf("saved-id"), ids)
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
        sending.send("a", null) { id, _ ->
            ids += id
            assertNull(send("a", Failed(REFUSED)))
            assertNull(send("b", Failed(REFUSED)))
            Accepted("ES-00000000")
        }
        send("a", Failed(REFUSED))
        assertEquals(1, ids.size)
        assertEquals(Accepted("ES-00000000"), sending.attempt.value?.outcome)
    }

    @Test
    fun anUnexpectedErrorEndsAsUnknown() {
        sending.send("a", null) { _, _ -> error("bug") }
        assertEquals(Unknown(REFUSED), sending.attempt.value?.outcome)
    }
}
