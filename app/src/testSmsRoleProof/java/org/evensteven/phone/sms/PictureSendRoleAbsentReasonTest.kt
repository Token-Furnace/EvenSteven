package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1153 pins: a picture send refused because a role is absent must FAIL with
 * the reason named (cause + fix in plain words, or the lost-role category the
 * display layer maps), never a silent false flattened into a generic
 * not-sent, and never SENT. Source pins (repo precedent:
 * [MmsLiveHonestSendStatusTest]) because these paths drive real Android
 * services this source set cannot host.
 */
class PictureSendRoleAbsentReasonTest {

    private fun read(name: String, dir: String = "smsRoleProof"): String = listOf(
        File("src/$dir/java/org/evensteven/phone/sms/$name"),
        File("app/src/$dir/java/org/evensteven/phone/sms/$name"),
    ).first { it.exists() }.readText()

    private fun eligibilityRead(name: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$name"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$name"),
    ).first { it.exists() }.readText()

    private fun window(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing window start: $start", from >= 0)
        val to = source.indexOf(end, from)
        assertTrue("missing window end: $end", to > from)
        return source.substring(from, to)
    }

    @Test
    fun holderPictureSendRefusesALostSmsRoleWithTheCategory() {
        val support = read("ProofCarrierSmsHistorySupport.kt")
        val send = window(support, "override fun sendPicture(", "override fun retryPictureSend(")
        assertTrue(
            "the closed role gate must return the lost-role category, never a bare false",
            send.contains("VoipMessageSendResult.Failed(\"sms_role_not_held\")"),
        )
        assertTrue(
            "the refusal must come before the send is attempted",
            send.indexOf("VoipMessageSendResult.Failed(\"sms_role_not_held\")") < send.indexOf("MmsLive.send("),
        )
        assertTrue("never SENT on refusal", !send.contains("Dispatched") || send.indexOf("Dispatched") > send.indexOf("MmsLive.send("))
    }

    @Test
    fun holderPictureRetryRefusesALostSmsRoleWithTheCategory() {
        val support = read("ProofCarrierSmsHistorySupport.kt")
        val retry = window(support, "override fun retryPictureSend(", "override fun retryPictureDownload(")
        assertTrue(
            "the closed role gate must return the lost-role category before any resend",
            retry.contains("VoipMessageSendResult.Failed(\"sms_role_not_held\")") &&
                retry.indexOf("VoipMessageSendResult.Failed(\"sms_role_not_held\")") < retry.indexOf("MmsLive.resend("),
        )
    }

    @Test
    fun entrySimNamesTheLostPhoneRoleWhenItHidesEverySim() {
        val entries = eligibilityRead("SmsRoleEntries.kt")
        val sim = window(entries, "private fun entrySim(", "class RespondEligibilityService")
        assertTrue(
            "no eligible SIM while the phone role blocks SIM access must name the cause",
            sim.contains("\"phone_role_not_held\""),
        )
        assertTrue("the cause is the phone role blocking SIM access", sim.contains("phoneRoleBlocksSimAccess("))
        assertTrue("the generic category stays for every other cause", sim.contains("\"no_subscription\""))
    }

    @Test
    fun carrierSendProblemNamesTheLostPhoneRoleAndTheEntryGateRoleLost() {
        val runtime = eligibilityRead("AndroidSmsDeliveryRuntime.kt")
        val problem = window(runtime, "internal fun carrierSendProblem(", "internal fun postMmsSendFailure(")
        assertTrue(
            "a lost phone role must read in plain words naming cause and fix",
            problem.contains("EvenSteven is not the default phone app"),
        )
        assertTrue(
            "the entry gate's role_lost must read like the lost SMS role",
            problem.contains("notif_sms_role_not_held_not_sent"),
        )
    }

    @Test
    fun composeScreenShowsRoleAbsentWordsNotOnlyTheGenericNotSent() {
        val entries = eligibilityRead("SmsRoleEntries.kt")
        val send = window(entries, "private fun sendPicture(recipient", "private fun showSending(")
        assertTrue(
            "the screen failure text must map role categories before the generic words",
            send.contains("sendFailureScreenText("),
        )
        assertTrue("generic words stay the fallback", send.contains("messages_mms_picture_not_sent"))
    }

    @Test
    fun threadSheetPictureSendMapsALostSmsRoleToPlainWords() {
        val tab = listOf(
            File("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt"),
        ).first { it.exists() }.readText()
        val send = window(tab, "val sendAttached = attached", "// Compute gate for this render")
        assertTrue(
            "the SIM picture send must map the lost-role category to plain words",
            send.contains("carrierFailureText("),
        )
        assertTrue("generic not-sent words stay for other refusals", send.contains("messages_mms_picture_not_sent"))
    }

    @Test
    fun threadSheetPictureRetryToastsRoleAbsentWords() {
        val tab = listOf(
            File("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt"),
        ).first { it.exists() }.readText()
        val retry = window(tab, "onRetryMessage = retry@", "takeFailed(")
        assertTrue(
            "the failed-picture retry must map the lost-role category to plain words",
            retry.contains("carrierFailureText("),
        )
    }
}
