package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1117 + #1107 wiring pins: a refused or unconfirmed picture/group send
 * posts the shade notice (result branch and abandoned-row clean-up), and
 * the SEND_SMS app-op is checked before hand-over so an ignored op settles
 * the row FAILED instead of stranding it in the outbox. The Android
 * receiver/notification site has no host-JVM harness in this source set
 * (precedent: [MmsLiveHonestSendStatusTest]); the abandoned-row reporting
 * is behaviour-tested in [MmsOutboxTest].
 */
class MmsFailureNoticeWiringTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    private val mmsLive: String = readSource("MmsLive.kt")
    private val transmit: String = mmsLive
        .substringAfter("private fun transmit(")
        .substringBefore("fun resend(")

    @Test
    fun ignoredSendOpSettlesFailedBeforeHandover() {
        assertTrue(
            "transmit must check the SEND_SMS app op before sendMultimediaMessage (#1107)",
            transmit.contains("sendSmsOpAllowed(c)"),
        )
        assertTrue(
            "an ignored op must settle the row FAILED, not strand it sending",
            transmit.contains("MESSAGE_BOX_FAILED"),
        )
        assertTrue(
            "the check must read the SEND_SMS app-op mode",
            mmsLive.contains("OPSTR_SEND_SMS") && mmsLive.contains("MODE_ALLOWED"),
        )
    }

    @Test
    fun refusedAndUnconfirmedResultsPostTheNotice() {
        val sentBranch = mmsLive
            .substringAfter("\"org.evensteven.phone.MMS_SENT\" ->")
            .substringBefore("\"org.evensteven.phone.MMS_FETCHED\"")
        assertTrue(
            "FAILED carrier verdict must post the failure notice (#1117)",
            sentBranch.contains("notifySendFailed(c, row, unconfirmed = false)"),
        )
        assertTrue(
            "UNCONFIRMED carrier verdict must post the not-confirmed notice (#1117)",
            sentBranch.contains("notifySendFailed(c, row, unconfirmed = true)"),
        )
    }

    @Test
    fun abandonedRowsPostTheNotice() {
        val settle = mmsLive
            .substringAfter("fun settleAbandoned(c: Context)")
            .substringBefore("private fun shrink(")
        assertTrue(
            "rows settled as not confirmed by the clean-up must be reported for the notice (#1117)",
            settle.contains("notifySendFailed(c, row, unconfirmed = true)"),
        )
    }
}
