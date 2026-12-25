package org.evensteven.phone.sms.eligibility

import java.io.File
import org.evensteven.phone.sms.eligibility.SmsRoleLostLogic.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Role-lost case: the user is told in the shade even when the app is not
 * opened (main's in-app banner covers the opened case). Plain JVM over
 * [SmsRoleLostLogic] plus wiring pins — no Robolectric in this repo.
 * On-device posting is owed to the emulator legs.
 */
class SmsRoleLostReceiverTest {

    private val changed = "android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED"

    @Test
    fun lostWithSuccessorPostsOtherAppText() {
        assertEquals(
            Action.POST_WITH_SUCCESSOR,
            SmsRoleLostLogic.decide(changed, isDefault = false, successorPackage = "com.other.sms"),
        )
    }

    @Test
    fun lostWithNoSuccessorPostsNoSuccessorText() {
        // "Texts arrive in the other app" would be false when no app holds
        // the role; the receiver must use the no-successor wording instead.
        assertEquals(
            Action.POST_NO_SUCCESSOR,
            SmsRoleLostLogic.decide(changed, isDefault = false, successorPackage = null),
        )
        assertEquals(
            Action.POST_NO_SUCCESSOR,
            SmsRoleLostLogic.decide(changed, isDefault = false, successorPackage = " "),
        )
    }

    @Test
    fun regainedCancelsAndOtherActionsIgnored() {
        assertEquals(
            Action.CANCEL,
            SmsRoleLostLogic.decide(changed, isDefault = true, successorPackage = "org.evensteven.phone"),
        )
        assertEquals(
            Action.IGNORE,
            SmsRoleLostLogic.decide("android.provider.Telephony.SMS_DELIVER", isDefault = false, successorPackage = null),
        )
        assertEquals(Action.IGNORE, SmsRoleLostLogic.decide(null, isDefault = false, successorPackage = null))
    }

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun receiverPostsCancelsAndKeepsItsOwnChannel() {
        val receiver = readSource("SmsRoleLostReceiver.kt")
        assertTrue("receiver must consult the pure decision", receiver.contains("SmsRoleLostLogic.decide"))
        assertTrue("successor comes from EXTRA_PACKAGE_NAME", receiver.contains("EXTRA_PACKAGE_NAME"))
        assertTrue(
            "with successor: text 1 wording",
            receiver.contains("R.string.notif_sms_role_lost"),
        )
        assertTrue(
            "without successor: main's true-either-way banner wording",
            receiver.contains("R.string.sms_role_lost_notice_body"),
        )
        assertTrue("regaining the role cancels the notice", receiver.contains("manager.cancel(NOTIFICATION_TAG"))
        assertTrue("quiet notice stays off the sms_carrier channel", receiver.contains("const val CHANNEL_ID = \"sms_role\""))
    }
}
