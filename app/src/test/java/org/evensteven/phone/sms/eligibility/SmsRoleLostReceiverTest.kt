package org.evensteven.phone.sms.eligibility

import java.io.File
import org.evensteven.phone.sms.eligibility.SmsRoleLostLogic.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Role-lost case: the user is told in the shade even when the app is not
 * opened (main's in-app banner covers the opened case). One wording for
 * both cases (Shri via coordinator): the notice never claims texts arrive
 * in another app. Plain JVM over [SmsRoleLostLogic] plus wiring pins —
 * no Robolectric in this repo. On-device posting was proven on emu5500
 * (previous wording); the wording itself is resource-verified here.
 */
class SmsRoleLostReceiverTest {

    private val changed = "android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED"

    @Test
    fun lostPostsTheOneNotice() {
        assertEquals(Action.POST, SmsRoleLostLogic.decide(changed, roleHeldFresh = false))
    }

    @Test
    fun regainedCancelsAndOtherActionsIgnored() {
        assertEquals(Action.CANCEL, SmsRoleLostLogic.decide(changed, roleHeldFresh = true))
        assertEquals(
            Action.IGNORE,
            SmsRoleLostLogic.decide("android.provider.Telephony.SMS_DELIVER", roleHeldFresh = false),
        )
        assertEquals(Action.IGNORE, SmsRoleLostLogic.decide(null, roleHeldFresh = false))
    }

    private fun readSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun receiverPostsCancelsAndKeepsItsOwnChannel() {
        val receiver = readSource("SmsRoleLostReceiver.kt")
        assertTrue("receiver must consult the pure decision", receiver.contains("SmsRoleLostLogic.decide"))
        assertTrue("title is Shri's one wording", receiver.contains("R.string.notif_sms_role_lost_title"))
        assertTrue("body is Shri's one wording", receiver.contains("R.string.notif_sms_role_lost)"))
        assertFalse(
            "no successor/other-app wording may remain",
            receiver.contains("sms_role_lost_notice_body"),
        )
        assertTrue(
            "receiver re-verifies the role fresh, never trusts the extra",
            receiver.contains("isSmsRoleHeld()"),
        )
        assertTrue("regaining the role cancels the notice", receiver.contains("manager.cancel(NOTIFICATION_TAG"))
        assertTrue("quiet notice stays off the sms_carrier channel", receiver.contains("const val CHANNEL_ID = \"sms_role\""))
    }

    /** #1513: texts and pictures that waited for the role are stored when it returns, not at the next app start. */
    @Test
    fun regainingTheRoleStoresWhatWaited() {
        val regained = readSource("SmsRoleLostReceiver.kt").substringAfter("Action.CANCEL -> {").substringBefore("Action.POST ->")
        assertTrue(regained.contains("retryFailedProviderInserts(app)"))
        assertTrue(regained.contains("MmsLive.finishKept(app)"))
        assertTrue("the process must live until it is done", regained.contains("goAsync()") && regained.contains("finish()"))
    }

    /** #1513: an unreadable announcement has no address; the automatic retry must not ask for it. */
    @Test
    fun automaticRetrySkipsUnreadableAnnouncements() {
        val retry = readSource("MmsLive.kt").substringAfter("fun retryPending(").substringBefore("MmsRetryPolicy.selectAutoRetry(")
        assertTrue(retry.contains("startsWith(MmsRules.UNREADABLE)) continue"))
    }
}
