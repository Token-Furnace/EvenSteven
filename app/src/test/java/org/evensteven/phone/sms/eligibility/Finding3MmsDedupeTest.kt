package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * Finding3 test-first proof for PR #1098 (EvenSteven@0c83e50aa).
 *
 * (a) MmsLive's duplicate NOTICE check keys on tr_id+ct_l with no sub_id, so a
 *     notice on another SIM with the same tr_id+ct_l is dropped as a duplicate
 *     and the message is lost silently.
 * (b) MmsLive.result alerts a download failure whenever the store returns < 0,
 *     including when the pending row is -1 (never written / gone): a false alert.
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

private fun arrivedDuplicateQuery(): String =
    liveSrc().substringAfter("fun arrived(").substringBefore("private val quiet")
        .substringAfter("val known = c.contentResolver.query")
        .substringBefore("?.use")

class Finding3MmsDedupeTest {

    @Test fun a_duplicateCheckIsScopedToTheArrivingSubscription() {
        val q = arrivedDuplicateQuery()
        assertTrue("(a) duplicate check must be scoped to the arriving SIM (sub_id)",
            q.contains("sub_id="))
        assertTrue("(a) duplicate check must still match the content location",
            q.contains("ct_l=?"))
    }

    @Test fun b_noAlertWhenTheWaitingRowNeverExisted() {
        val fetched = liveSrc().substringAfter("\"org.evensteven.phone.MMS_FETCHED\" ->")
        val block = fetched.substringBefore("if (tid != null)")
        val failureGuard = block.contains("stored < 0") &&
            (block.contains("row >= 0") || block.contains("row > 0") ||
             block.contains("waiting != null"))
        assertTrue("(b) the download-failure alert must be suppressed when there is no "
            + "real pending row (row < 0 / gone)", failureGuard)
    }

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
}
