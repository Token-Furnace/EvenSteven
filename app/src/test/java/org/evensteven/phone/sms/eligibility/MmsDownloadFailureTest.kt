package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #42: a failed picture-message download must say so in the conversation,
 * keep saying so after a process restart (existing provider resp_st column, no
 * schema change), and still let a tap retry without starting two downloads.
 *
 * The pure state decisions are behaviour-tested on [MmsRules]; the Android
 * ContentResolver wiring is source-pinned like [MmsLiveHonestSendStatusTest]
 * because MmsLive has no host-JVM harness in this source set.
 */
class MmsDownloadFailureTest {

    private fun readSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    private val live = readSource("MmsLive.kt")
    private val support = readSource("../ProofCarrierSmsHistorySupport.kt")

    private val rows = live.substringAfter("fun rows(")
    private val notify = live.substringAfter("private fun notifyDownloadFailed(").substringBefore("private fun retryKnown(")
    private val fetch = live.substringAfter("private fun fetch(").substringBefore("private fun addresses(")

    @Test
    fun onlyAMarkedWaitingRowIsAFailedDownload() {
        assertTrue(MmsRules.downloadFailed(130, MmsRules.DOWNLOAD_FAILED_RESP))
        assertFalse("never tried", MmsRules.downloadFailed(130, null))
        assertFalse("an ordinary provider status is not our mark", MmsRules.downloadFailed(130, 0x80))
        assertFalse("the stored message", MmsRules.downloadFailed(132, MmsRules.DOWNLOAD_FAILED_RESP))
        assertFalse("an unconfirmed send", MmsRules.downloadFailed(128, MmsRules.DOWNLOAD_FAILED_RESP))
    }

    @Test
    fun aFailureIsWrittenOnTheRowEvenForAQuietRetry() {
        val mark = notify.indexOf("markDownload(c, row, failed = true)")
        assertTrue("marked before the quiet return", mark >= 0 && mark < notify.indexOf("if (row in quiet)"))
        assertTrue(live.contains("put(Telephony.BaseMmsColumns.RESPONSE_STATUS, MmsRules.DOWNLOAD_FAILED_RESP)"))
    }

    @Test
    fun theConversationSaysFailedAndKeepsTheRetryId() {
        assertTrue(rows.contains("if (MmsRules.downloadFailed(q.getInt(4), respSt)) R.string.messages_mms_download_failed"))
        assertTrue(rows.contains("else R.string.messages_mms_picture_not_downloaded"))
        assertTrue(rows.contains("\"mms:\$id:pending\""))
    }

    @Test
    fun aTappedRetryShowsWaitingAgainAndASecondTapStartsNothing() {
        val guard = fetch.indexOf("if (!fetching.add(row))")
        val clear = fetch.indexOf("if (!silent) markDownload(c, row, failed = false)")
        assertTrue("cleared only after the in-flight guard, and not by silent retries", guard >= 0 && clear > guard)
    }

    @Test
    fun aPermanentCarrierErrorStopsRetryButKeepsTheWaitingRow() {
        // #1394: on a permanent carrier status the waiting row stays (marked
        // failed by notifyDownloadFailed) but its content location is dropped,
        // scoped to pending rows only; a transient status keeps the location.
        val fetched = live.substringAfter("\"org.evensteven.phone.MMS_FETCHED\"")
        val permanent = fetched.substringAfter("MmsWire.RetrieveOutcome.PERMANENT").substringBefore("MmsWire.RetrieveOutcome.TRANSIENT")
        assertTrue(permanent.contains("notifyDownloadFailed(c, row, sub)"))
        assertTrue("{\"ct_l\"} cleared only for permanent", permanent.contains("putNull(\"ct_l\")"))
        assertTrue(permanent.contains("\"m_type=130\""))
        val transient = fetched.substringAfter("MmsWire.RetrieveOutcome.TRANSIENT").substringBefore("MmsWire.RetrieveOutcome.RETRIEVED")
        assertTrue(transient.contains("notifyDownloadFailed(c, row, sub)"))
        assertFalse("transient keeps the location so it stays retryable", transient.contains("putNull"))
    }

    @Test
    fun aReannouncementRecognizesTheClearedPermanentRow() {
        // #1394: after the location clear, arrival dedupe must still find the
        // row (failure mark on a null location) or every re-announcement
        // would store another waiting row for the same permanent failure.
        assertTrue(live.contains("(ct_l IS NULL AND \${Telephony.BaseMmsColumns.RESPONSE_STATUS}=\${MmsRules.DOWNLOAD_FAILED_RESP})"))
        assertTrue(live.contains("\"m_type IN (130,132) AND tr_id=? AND (ct_l=? OR (ct_l IS NULL AND"))
    }

    @Test
    fun anOpenConversationFollowsTheMmsRows() {
        val observe = support.substringAfter("override fun startObserving(").substringBefore("return AutoCloseable")
        assertTrue(observe.contains("Telephony.Mms.CONTENT_URI"))
    }
}
