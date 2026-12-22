package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 no-silent-text-failure pins for [ProofCarrierSmsHistorySupport]
 * (proposed test 9 in the lead hunt, suspects S19/S20/S21): provider-row
 * writes (`SmsReports.writeRow`, `failAbandonedOutbox`, `insertProviderRow`)
 * swallowed every failure with a bare `runCatching`. When the FAILED
 * marking itself could not land, the provider row kept showing
 * "sending" (outbox) forever with no trace that recording the failure
 * had failed.
 *
 * Required behaviour pinned here: each swallowed write records its
 * failure by exception category (never address/body) instead of
 * vanishing. Source pins (repo precedent:
 * EngineSwitchSynchronizationTest) because the support class drives a
 * real Android ContentResolver and this source set has no device harness.
 */
class ProofCarrierRowFailureLoggingTest {

    private val source = read("ProofCarrierSmsHistorySupport.kt")

    private fun read(name: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/$name"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/$name"),
    ).first { it.exists() }.readText()

    private fun window(start: String, end: String, source: String = this.source): String {
        val from = source.indexOf(start)
        assertTrue("missing window start: $start", from >= 0)
        val to = source.indexOf(end, from)
        assertTrue("missing window end: $end", to > from)
        return source.substring(from, to)
    }

    @Test
    fun providerRowFailureKeepsFailureVisible() {
        val update = window("private fun writeRow(", "class SmsReportReceiver", read("SmsReportLedger.kt"))
        assertTrue(
            "writeRow failure must log its category instead of swallowing the FAILED marking failure silently",
            update.contains("onFailure") &&
                update.contains("carrier provider row update failed category=")
        )
        assertFalseLeaks(update)

        val abandoned = window(
            "private fun failAbandonedOutbox(",
            "override fun sendPicture(",
        )
        assertTrue(
            "failAbandonedOutbox failure must log its category instead of leaving abandoned rows showing sending forever",
            abandoned.contains("onFailure") &&
                abandoned.contains("carrier abandoned outbox cleanup failed category=")
        )
        assertFalseLeaks(abandoned)

        val insert = window("private fun insertProviderRow(", "private fun failAbandonedOutbox(")
        assertTrue(
            "insertProviderRow failure must log its category instead of silently flowing into a no-row send",
            insert.contains("onFailure") &&
                insert.contains("carrier provider row insert failed category=")
        )
        assertFalseLeaks(insert)
    }

    @Test
    fun nothingGoesToTheRadioWithoutARowThatCanShowItsOutcome() {
        val send = window("override fun send(", "override fun takeFailed(")
        val refusal = send.indexOf("if (row == null) return VoipMessageSendResult.Failed(\"not_stored\")")
        assertTrue("a text without a stored row must be refused", refusal >= 0)
        assertTrue("the refusal must come before the send", refusal < send.indexOf("sendNow("))
    }

    @Test
    fun aNewRowMayBeRetriedEvenWhenItsIdWasUsedBefore() {
        val send = window("override fun send(", "override fun takeFailed(")
        val released = send.indexOf("takenForRetry.rowInserted(rowId)")
        assertTrue("a stored row must end an older claim on its reused id", released >= 0)
        assertTrue("the claim must end before the send can fail", released < send.indexOf("sendNow("))
    }

    private fun assertFalseLeaks(window: String) {
        // Category lines carry the exception class only, never content:
        // every category= interpolation in the window is the class name.
        assertTrue(
            "row-failure logs must be category-only (exception class, no content)",
            window.contains("category=${'$'}{it.javaClass.simpleName}")
        )
    }
}
