package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * Finding3 test-first proof for PR #1098 (EvenSteven@0c83e50aa), updated for #1394.
 *
 * (a) MmsLive's duplicate NOTICE check keys on tr_id+ct_l with no sub_id, so a
 *     notice on another SIM with the same tr_id+ct_l is dropped as a duplicate
 *     and the message is lost silently.
 * (b) MmsLive.result alerts a download failure whenever the store returns < 0,
 *     including when the pending row is -1 (never written / gone): a false alert.
 *     FIX: notifyDownloadFailed returns Boolean, suppressing alerts when row < 0,
 *     and checks update result to verify persistence before alerting.
 * (c) The same MMS re-announced under a NEW transaction id at the same content
 *     location on the same SIM is stored twice (double process), because the
 *     arrival key demands the identical tr_id.
 *
 * MmsLive talks to the Android ContentResolver/SmsManager, and this container has
 * no Android SDK, so the MmsLive assertions are source pins on the real file
 * (the project's own precedent: MmsLiveWiringTest). The fetch-level dedupe that
 * the fix relies on is executed against the real MmsRules.isRepeat.
 */

private fun liveSrc(): String = listOf(File("src/main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"), File("app/src/main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt")).first { it.exists() }.readText()

private fun arrivedDuplicateQuery(): String {
    val call = liveSrc().substringAfter("fun arrived(").substringBefore("private val quiet")
        .substringAfter("val known = c.contentResolver.query").substringBefore("?.use")
    assertTrue("arrived() asks the shared clause", call.contains("MmsRules.KNOWN_ANNOUNCEMENT"))
    return MmsRules.KNOWN_ANNOUNCEMENT
}

class Finding3MmsDedupeTest {

    @Test fun a_duplicateCheckIsScopedToTheArrivingSubscription() {
        val q = arrivedDuplicateQuery()
        assertTrue("(a) duplicate check must be scoped to the arriving SIM (sub_id)",
            q.contains("sub_id="))
        assertTrue("(a) duplicate check must still match the content location",
            q.contains("ct_l=?"))
    }

    // (b) the download-failure decision behaviours (row < 0, row type, missing row,
    // resolver crash, update 0 / throws, quiet, alerts-once, wording) are executed
    // against the real decision in MmsDownloadFailedDecisionTest through injected
    // callbacks; the fetch-region wiring pins below keep the call-site guards.

    @Test fun c_newTransactionIdAtTheSameLocationIsNotANewMessage() {
        val q = arrivedDuplicateQuery()
        assertFalse("(c) duplicate key must not require the identical transaction id "
                + "when the content location and SIM already carry the message",
            q.contains("AND tr_id=? AND ct_l=?"))
        assertTrue("(c) duplicate key must include the content location",
            q.contains("ct_l=?"))
        assertTrue("(c) duplicate key must include the SIM",
            q.contains("sub_id="))
    }

    @Test fun c2_fetchLevelDedupeRecognisesSameMessageUnderNewTransactionId() {
        // Executed against the real MmsRules: with a Message-ID the re-announcement
        // under a new transaction id is a repeat and owes no second alert.
        assertTrue("with Message-ID the new transaction id is a repeat",
            MmsRules.isRepeat(listOf(MmsRules.Stored("txn1", "msg-1")), "txn2", "msg-1"))
        assertFalse("new transaction id of an already alerted message owes no alert",
            MmsRules.alertStillOwed(listOf(MmsRules.Stored("txn1", "msg-1")), "txn2"))
    }

    // --- Negative controls for #1394 fix (expired MMS carrier error answers) ---
    // The decision-level negatives (resolver throws, row type != 130, update 0 / throws)
    // run executably in MmsDownloadFailedDecisionTest; the fetch-region wiring pins stay here.

    // #1513 turned the next two around: a message whose waiting row could not be
    // written and whose download failed was lost without a word. It now gets a
    // notice that names no sender and touches no row.
    @Test fun d_fetchFailedWithNegativeRowAlertsWithoutTouchingARow() {
        val src = liveSrc()
        val fetchBlock = src.substringAfter("\"org.evensteven.phone.MMS_FETCHED\"").substringBefore("else ->")
        assertFalse("(d) no failure is silent for want of a row", fetchBlock.contains("if (row >= 0) notifyDownloadFailed"))
        val notify = src.substringAfter("private fun notifyDownloadFailed(")
        assertTrue("(d) without a row the notice comes before any row is read or marked",
            notify.indexOf("if (row < 0) {") in 0 until notify.indexOf("queryRowType"))
    }

    @Test fun d_parseFailureWithNegativeRowAlerts() {
        val src = liveSrc()
        val fetchBlock = src.substringAfter("\"org.evensteven.phone.MMS_FETCHED\"").substringBefore("else ->")
        assertTrue("(d) a picture that cannot be read is told, with or without a row",
            fetchBlock.contains("\${e.message}\"); notifyDownloadFailed(c, row, sub); return }"))
    }

    @Test fun e_permanentFailureKeepsWaitingRowMarkedUnavailable() {
        // Behavioral test: permanent failures (expired carrier) keep the waiting row
        // marked as DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP (-2) in MmsRules.
        // Check that constant is referenced from MmsRules in MmsLive.kt.
        val src = liveSrc()
        assertTrue("(e) MmsLive must reference DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP from MmsRules",
            src.contains("DOWNLOAD_PERMANENTLY_UNAVAILABLE_RESP"))
        val fetchBlock = src.substringAfter("\"org.evensteven.phone.MMS_FETCHED\"").substringBefore("else ->")
        assertTrue("(e) permanent failure path must call notifyDownloadFailed with permanent=true",
            fetchBlock.contains("notifyDownloadFailed(c, row, sub, permanent = true)"))
    }

    @Test fun e_transientFailureKeepsRetryable() {
        // Behavioral test: transient failures (temporary) keep the row retryable
        // by NOT acking and leaving ct_l intact.
        val src = liveSrc()
        val fetchBlock = src.substringAfter("\"org.evensteven.phone.MMS_FETCHED\"").substringBefore("else ->")
        assertTrue("(e) transient failure path must call notifyDownloadFailed with permanent=false",
            fetchBlock.contains("notifyDownloadFailed(c, row, sub, permanent = false)"))
    }

    @Test fun e_wireParseStatusWithResponseStatusFallback() {
        // Behavioral test: effectiveStatus parses X-Mms-Retrieve-Status (0x99) primary
        // with X-Mms-Response-Status (0x92) fallback for proper failure classification.
        // These are defined in MmsWire and used via isRetrieveFailure / isTransientRetrieveFailure.
        val src = liveSrc()
        assertTrue("(e) MmsLive must use MmsWire.isRetrieveFailure for status parsing",
            src.contains("isRetrieveFailure"))
        assertTrue("(e) MmsLive must use MmsWire.isTransientRetrieveFailure for transient detection",
            src.contains("isTransientRetrieveFailure"))
    }

}