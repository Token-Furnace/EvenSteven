package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1 source pins (Refs #450 #42): an unreadable (-2) or unknown (-1/null)
 * M-Send.conf answer must NEVER render as SENT. Only carrier-accepted
 * (ok && status 0x80) may produce SENT; ok && status<0 is UNKNOWN/unconfirmed
 * (persisted via resp_st, rendered "Not confirmed" by the mapper's
 * FAILED+unconfirmed rule); definitive refusal and ok=false stay FAILED.
 *
 * Source pins because the Android receiver/ContentResolver site has no
 * host-JVM harness in this source set (precedent:
 * [EligibilityFailureLoggingTest]). The pure half of the decision,
 * [MmsWire.sendOutcome], is behaviour-tested in [MmsWireTest].
 */
class MmsLiveHonestSendStatusTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    private val mmsLive: String = readSource("MmsLive.kt")

    private val sentBranch: String = mmsLive
        .substringAfter("\"org.evensteven.phone.MMS_SENT\" ->")
        .substringBefore("\"org.evensteven.phone.MMS_FETCHED\"")

    @Test
    fun onlyCarrierAcceptedProducesSent() {
        assertFalse(
            "old 'good' rule must be gone: unreadable/unknown (st<0) must never count as sent",
            mmsLive.contains("st == 0x80 || st < 0"),
        )
        assertFalse(
            "old 'good = ok && (...)' rule must be gone",
            mmsLive.contains("val good = ok &&"),
        )
        assertTrue(
            "MMS_SENT must settle through the pure honest policy MmsWire.sendOutcome",
            sentBranch.contains("MmsWire.sendOutcome("),
        )
        assertTrue(
            "unconfirmed outcome must be logged with its own honest category, never 'sent'",
            sentBranch.contains("\"unconfirmed\""),
        )
        assertTrue(
            "accepted outcome logs the sent category",
            sentBranch.contains("\"sent\""),
        )
    }

    @Test
    fun unconfirmedAnswerPersistsRespStWithMissingColumnFallback() {
        val box = mmsLive.substringAfter("private fun box(")
        assertTrue(
            "box() must write Telephony.BaseMmsColumns.RESPONSE_STATUS (resp_st) so the unconfirmed fact survives restart",
            box.contains("RESPONSE_STATUS"),
        )
        assertTrue(
            "box() must wrap the resp_st write so a missing column degrades to the plain msg_box write instead of crashing the receiver",
            box.contains("catch") && box.contains("msg_box"),
        )
        assertTrue(
            "the unconfirmed branch must box FAILED with the negative resp_st marker (st<0 written only there)",
            sentBranch.contains("MESSAGE_BOX_FAILED") && sentBranch.contains("respSt"),
        )
    }

    @Test
    fun rowsMarksUnconfirmedFailedMmsRowsAndReadsEveryRowUncapped() {
        val rows = mmsLive.substringAfter("fun rows(")
        assertTrue(
            "rows() must load every row since #1110, _id DESC without LIMIT",
            rows.contains("\"_id DESC\"") && !rows.contains("LIMIT"),
        )
        assertTrue(
            "rows() must read resp_st so a persisted unconfirmed answer survives restart",
            rows.contains("RESPONSE_STATUS") || rows.contains("resp_st"),
        )
        assertTrue(
            "rows() must set CarrierSmsRow.unconfirmed for FAILED rows carrying the negative resp_st marker",
            rows.contains("unconfirmed") && rows.contains("isUnconfirmedRespStatus"),
        )
    }
}
