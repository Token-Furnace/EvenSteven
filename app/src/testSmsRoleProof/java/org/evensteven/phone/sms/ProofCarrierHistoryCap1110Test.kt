package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1110 source pins: the history readers must load every row instead of
 * capping newest-first across all threads (500 SMS / 40 MMS). The capped
 * loops and the LIMIT-40 MMS sort are gone; mapper-seam tests pin retention
 * (CarrierSmsHistoryCap1110Test). Emulator behaviour proof was NOT RUN at fix
 * time (emulator door blocked from the fix environment) — seeded-provider
 * emulator leg still owed, see PR #1110 body.
 */
class ProofCarrierHistoryCap1110Test {

    private val support = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
    ).first { it.exists() }.readText()

    private val mmsLive = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsLive.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun smsHistoryLoadHasNoCapLoop() {
        val load = support.substringAfter("private fun loadHistory(")
        assertTrue(
            "the SMS history load must collect every row of the cursor",
            load.contains("while (cursor.moveToNext()) out += smsRow(cursor)"),
        )
        assertFalse("the MAX_ROWS cap loop must be gone", load.contains("out.size < MAX_ROWS"))
        assertTrue("the load still orders by insert order _id DESC", load.contains("\"\${Telephony.Sms._ID} DESC\""))
    }

    @Test
    fun mmsRowsLoadHasNoCap() {
        val rows = mmsLive.substringAfter("fun rows(")
        assertTrue("rows() must keep the half-written-row base selection", rows.contains("NOT LIKE '\${MmsRules.INCOMPLETE}%'"))
        assertTrue("rows() must sort by insert order _id DESC", rows.contains("\"_id DESC\""))
        assertFalse("rows() must carry no LIMIT cap anymore (#1110)", rows.contains("LIMIT"))
        assertFalse("the newest-40 include-ids branch must be gone", rows.contains("includeIds"))
    }
}
