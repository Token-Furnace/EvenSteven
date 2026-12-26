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
        assertTrue("permanent carrier-unavailable is also a failed download", MmsRules.downloadFailed(130, MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP))
        assertTrue(MmsRules.downloadPermanentlyUnavailable(130, MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP))
        assertFalse("temporary failure is not permanent-unavailable", MmsRules.downloadPermanentlyUnavailable(130, MmsRules.DOWNLOAD_FAILED_RESP))
        assertFalse("never tried", MmsRules.downloadFailed(130, null))
        assertFalse("an ordinary provider status is not our mark", MmsRules.downloadFailed(130, 0x80))
        assertFalse("the stored message", MmsRules.downloadFailed(132, MmsRules.DOWNLOAD_FAILED_RESP))
        assertFalse("an unconfirmed send", MmsRules.downloadFailed(128, MmsRules.DOWNLOAD_FAILED_RESP))
    }

    @Test
    fun aFailureIsWrittenOnTheRowEvenForAQuietRetry() {
        val mark = notify.indexOf("markDownload(c, row, failed = true, permanent = permanent)")
        assertTrue("marked before the quiet return", mark >= 0 && mark < notify.indexOf("if (row in quiet)"))
        assertTrue(live.contains("put(Telephony.BaseMmsColumns.RESPONSE_STATUS, if (permanent) MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP else MmsRules.DOWNLOAD_FAILED_RESP)"))
    }

    @Test
    fun theConversationSaysFailedAndKeepsTheRetryId() {
        assertTrue(rows.contains("downloadPermanentlyUnavailable(q.getInt(4), respSt) -> R.string.messages_mms_picture_unavailable"))
        assertTrue(rows.contains("downloadFailed(q.getInt(4), respSt) -> R.string.messages_mms_download_failed"))
        assertTrue(rows.contains("R.string.messages_mms_picture_not_downloaded"))
        assertTrue(rows.contains("\"mms:\$id:pending\""))
    }

    @Test
    fun aTappedRetryShowsWaitingAgainAndASecondTapStartsNothing() {
        val guard = fetch.indexOf("if (!fetching.add(row))")
        val clear = fetch.indexOf("if (!silent) markDownload(c, row, failed = false)")
        assertTrue("cleared only after the in-flight guard, and not by silent retries", guard >= 0 && clear > guard)
    }

    @Test
    fun anOpenConversationFollowsTheMmsRows() {
        val observe = support.substringAfter("override fun startObserving(").substringBefore("return AutoCloseable")
        assertTrue(observe.contains("Telephony.Mms.CONTENT_URI"))
    }

    @Test
    fun retrieveStatusFailureIsNotStoredAndKeepsWaitingRow() {
        val fetchBranch = live.substringAfter("\"org.evensteven.phone.MMS_FETCHED\" ->").substringBefore("else -> log(\"ACK")
        val guard = fetchBranch.indexOf("MmsWire.isRetrieveFailure(r.retrieveStatus)")
        val store = fetchBranch.indexOf("store(c, sub, Telephony.Mms.MESSAGE_BOX_INBOX")
        val deleteWaiting = fetchBranch.indexOf("c.contentResolver.delete(ContentUris.withAppendedId(MMS, row)")
        assertTrue("retrieve-status failure guarded before store", guard >= 0 && store > guard)
        assertTrue("retrieve-status failure returns before deleting the waiting row", fetchBranch.indexOf("return", guard) in (guard + 1) until store)
        assertTrue("temporary failure stays retryable (marked not failed)", fetchBranch.contains("notifyDownloadFailed(c, row, sub, permanent = false)"))
        assertTrue("permanent failure marked unavailable", fetchBranch.contains("notifyDownloadFailed(c, row, sub, permanent = true)"))
        // waiting row is never deleted on this path
        assertTrue(deleteWaiting > store)
    }

    @Test
    fun transientBranchLeavesCtLUntouched() {
        // The transient segment (notifyDownloadFailed with permanent = false)
        // does not clear ct_l; markDownload puts only RESPONSE_STATUS, not ct_l.
        val transientSegment = notify // notify = substringAfter("private fun notifyDownloadFailed(").substringBefore("private fun retryKnown(")
        assertTrue("transient branch has no putNull on ct_l", !transientSegment.contains("putNull(\"ct_l\")"))
        // Permanent segment does put RESPONSE_STATUS but also does not touch ct_l
        val permanentSegment = live.substringAfter("private fun notifyDownloadFailed(c, row, sub, permanent: Boolean = false) {").substringBefore("if (row in quiet) return")
        assertTrue("permanent branch has no putNull on ct_l", !permanentSegment.contains("putNull(\"ct_l\")"))
    }

    @Test
    fun permanentBranchKeepsCtLandHasAck() {
        // Permanent branch in MMS_FETCHED keep ct_l (no putNull) and acks
        val permanentBody = live.substringAfter("\"org.evensteven.phone.MMS_FETCHED\" -> {").substringBefore("if (stored < 0) { log(\"FETCH category=store_failed\")")
        // ACKED sendMultimediaMessage present in permanent segment
        assertTrue("permanent segment acks via sendMultimediaMessage with ACKED pending", permanentBody.contains("sendMultimediaMessage") && permanentBody.contains("\"ACKED\""))
        // ct_l is kept (no putNull) in the markDownload path for permanent failures
        assertTrue("permanent markDownload has no putNull on ct_l", !live.contains("putNull(\"ct_l\")"))
    }

    @Test
    fun rePushDedupeClausePresent() {
        // The re-push dedupe clause extended with OR branch for permanently-unavailable rows.
        // The source stores the OR-branch clause: m_type=130 AND (ct_l=? OR (m_type=130 AND RESPONSE_STATUS=-2)),
        // where -2 = MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP.
        // Verify the OR branch is present in the full source (pin matches source file bytes).
        val clause = "m_type=130 AND RESPONSE_STATUS=\${MmsRules.DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP}"
        assertTrue("re-push dedupe clause contains OR branch for permanent unavailable",
            live.contains(clause))
    }
}
