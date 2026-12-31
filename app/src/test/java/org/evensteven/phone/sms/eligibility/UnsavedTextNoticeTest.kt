package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The not-saved notice can be the only copy of its text. The notice itself is
 * cut by Android when long, so it must stay until Discard and its tap must
 * carry the whole text to the popup, which scrolls (HeldTextDialogScrollTest).
 * The rules around it run for real in [HeldTextAlertTest].
 */
class UnsavedTextNoticeTest {
    private fun readSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun theNoticeStaysAndItsTapCarriesTheWholeText() {
        val popup = readSource("HeldTextPopup.kt")
        assertTrue("held notices stay put (ongoing)", popup.contains("setOngoing(true)"))
        assertTrue("held notices never auto-cancel away", popup.contains("setAutoCancel(false)"))
        assertTrue("the tap opens the dialog", popup.contains("heldTextIntent(context, rowId)"))
        assertTrue("the whole text, not the preview", popup.contains("putExtra(HeldTextRow.EXTRA_BODY, body)"))
        assertTrue("the big notice is not cut by us", popup.contains("bigText(sender + \": \" + body)"))
        assertTrue("approved heading", popup.contains("R.string.held_text_notif_title"))
        assertTrue(
            "held heads-up uses its own HIGH channel",
            popup.contains("sms_held") && popup.contains("IMPORTANCE_HIGH"),
        )
        assertTrue("no full-screen intent (Play policy)", !popup.contains("setFullScreenIntent"))
    }

    @Test
    fun eachHeldNoticeIsItsOwnGroupSoAndroidNeverBundlesThem() {
        val popup = readSource("HeldTextPopup.kt")
        assertTrue(
            "every notice carries a group of its own, per row, so Android cannot bundle them into one collapsed group",
            popup.contains(".setGroup(tag)"),
        )
        assertTrue("the group follows the notice's own tag, one per row", popup.contains("val tag = \"sms_held:\" + rowId"))
    }

    @Test
    fun appStartNoticesTextsNeverAnnounced() {
        val duty = readSource("AndroidSmsDeliveryRuntime.kt")
            .substringAfter("internal fun notifyHeldTexts(").substringBefore("private const val HELD_AT_START")
        assertTrue(duty.contains("unacknowledgedHeld()") && duty.contains("postCarrierStorageFailureAlert("))
    }
}
