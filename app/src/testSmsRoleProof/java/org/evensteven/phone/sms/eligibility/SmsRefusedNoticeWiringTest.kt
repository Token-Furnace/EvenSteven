package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1141 wiring pins: a text the strict decoder refuses (or an intake
 * exception, or a rejected execution) posts the shade notice instead of
 * ending in a diagnostic record only. The receiver/notification site has
 * no host-JVM harness in this source set (precedent:
 * [MmsLiveHonestSendStatusTest]).
 */
class SmsRefusedNoticeWiringTest {

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    private val intake: String = readSource("SmsCompleteMessageIntake.kt")
    private val runtime: String = readSource("AndroidSmsDeliveryRuntime.kt")

    @Test
    fun refusedOutcomePostsTheNotice() {
        assertTrue(
            "a Refused outcome must post the refused-text notice (#1141)",
            intake.contains("outcome is IntakeOutcome.Refused"),
        )
    }

    @Test
    fun exceptionAndRejectedExecutionPostTheNotice() {
        val notices = Regex("postRefusedSmsAlert\\(context, intent\\)").findAll(intake).count()
        assertTrue(
            "refusal, worker exception and rejected execution each post the notice (found $notices)",
            notices >= 3,
        )
    }

    @Test
    fun noticeFallsBackToAndroidDecoder() {
        val helper = runtime
            .substringAfter("internal fun postRefusedSmsAlert(")
            .substringBefore("class CarrierSmsReplyReceiver")
        assertTrue(
            "the notice must try Android's own decoder for sender and text (#1141)",
            helper.contains("Telephony.Sms.Intents.getMessagesFromIntent"),
        )
        assertTrue(
            "the notice must say plainly that the text could not be read",
            helper.contains("R.string.notif_refused_sms"),
        )
    }
}
