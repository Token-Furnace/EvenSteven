package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone-rejects case (platform SMS_REJECTED / SIM_FULL): the user is told.
 * Plain JVM over [SmsRejectedLogic] plus wiring pins — no Robolectric in
 * this repo, and the public broadcasts carry no sender/text/reason extras
 * to show. On-device posting is owed to the emulator legs.
 */
class SmsRejectedReceiverTest {

    @Test
    fun alertsOnBothRejectActionsWhenRoleHeld() {
        assertTrue(SmsRejectedLogic.shouldAlert("android.provider.Telephony.SMS_REJECTED", roleHeld = true))
        assertTrue(SmsRejectedLogic.shouldAlert("android.provider.Telephony.SIM_FULL", roleHeld = true))
    }

    @Test
    fun noAlertWithoutRoleOrForOtherActions() {
        assertFalse(SmsRejectedLogic.shouldAlert("android.provider.Telephony.SMS_REJECTED", roleHeld = false))
        assertFalse(SmsRejectedLogic.shouldAlert("android.provider.Telephony.SIM_FULL", roleHeld = false))
        assertFalse(SmsRejectedLogic.shouldAlert("android.provider.Telephony.SMS_DELIVER", roleHeld = true))
        assertFalse(SmsRejectedLogic.shouldAlert(null, roleHeld = true))
    }

    @Test
    fun duplicateRejectionStaysQuiet() {
        // RESULT_SMS_DUPLICATED (5): the text is already in the list.
        assertFalse(
            SmsRejectedLogic.shouldAlert(
                "android.provider.Telephony.SMS_REJECTED", roleHeld = true, resultCode = 5,
            )
        )
        // RESULT_SMS_OUT_OF_MEMORY (3) still alerts.
        assertTrue(
            SmsRejectedLogic.shouldAlert(
                "android.provider.Telephony.SMS_REJECTED", roleHeld = true, resultCode = 3,
            )
        )
    }

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun receiverUsesTheDecisionAndANeverReplacedNotice() {
        val receiver = readSource("SmsRejectedReceiver.kt")
        assertTrue("receiver must consult the pure decision", receiver.contains("SmsRejectedLogic.shouldAlert"))
        assertTrue(
            "a throwing role check must fail closed, not crash",
            receiver.contains("getOrDefault(false)"),
        )
        val alert = readSource("SmsReceptionAlert.kt")
        assertTrue(
            "two rejections in a row must not hide each other (unique tag)",
            alert.contains("\"sms_rejected:\" + System.nanoTime()"),
        )
        assertTrue("notice text is the receive-failed sentence", alert.contains("R.string.notif_sms_receive_failed"))
    }
}
