package org.evensteven.phone.sms.eligibility

import java.io.File
import org.evensteven.phone.sms.eligibility.FlashSmsLogic.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 3GPP TS 23.038 section 4: a class 0 (flash) SMS is displayed immediately and
 * not automatically stored — but only when it can be shown. Plain JVM tests
 * over [FlashSmsLogic] (no Robolectric in this repo; the Android glue in
 * FlashSms is pinned by source, precedent [SmsRefusedNoticeWiringTest]).
 * The on-device showing itself is owed to the emulator legs.
 */
class FlashSmsTest {

    @Test
    fun class0OnlyIsFlash() {
        assertTrue(FlashSmsLogic.isFlash(listOf("CLASS_0")))
        assertTrue(FlashSmsLogic.isFlash(listOf("CLASS_0", "CLASS_0")))
    }

    @Test
    fun normalMixedEmptyAndUnknownAreNotFlash() {
        assertFalse(FlashSmsLogic.isFlash(listOf("CLASS_1")))
        assertFalse(FlashSmsLogic.isFlash(listOf("CLASS_NONE")))
        assertFalse(FlashSmsLogic.isFlash(listOf("CLASS_0", "CLASS_1")))
        assertFalse(FlashSmsLogic.isFlash(listOf(null)))
        assertFalse(FlashSmsLogic.isFlash(emptyList()))
    }

    @Test
    fun flashShownWhenItCanBeShown() {
        assertEquals(
            Decision.SHOW_AND_DO_NOT_STORE,
            FlashSmsLogic.decide(listOf("CLASS_0"), canShow = true),
        )
    }

    @Test
    fun flashKeptWhenItCannotBeShown() {
        // Notifications off / blocked / no permission: the text must be kept
        // through the normal store-and-alert path, never dropped unseen.
        assertEquals(
            Decision.STORE_NORMALLY,
            FlashSmsLogic.decide(listOf("CLASS_0"), canShow = false),
        )
    }

    @Test
    fun normalTextStoredEvenWhenShowingIsPossible() {
        assertEquals(
            Decision.STORE_NORMALLY,
            FlashSmsLogic.decide(listOf("CLASS_1"), canShow = true),
        )
    }

    @Test
    fun bodyJoinsPartsAndSenderIsFirstNonBlank() {
        assertEquals("hello world", FlashSmsLogic.bodyOf(listOf("hello ", null, "world")))
        assertEquals("", FlashSmsLogic.bodyOf(listOf(null, null)))
        assertEquals("+1000", FlashSmsLogic.senderOf(listOf(null, " ", "+1000", "+2000")))
        assertEquals("", FlashSmsLogic.senderOf(listOf(null, "")))
    }

    @Test
    fun nothingToShowIsNotShowable() {
        assertFalse(FlashSmsLogic.isShowable("", ""))
        assertTrue(FlashSmsLogic.isShowable("+1000", ""))
        assertTrue(FlashSmsLogic.isShowable("", "hi"))
    }

    // --- wiring pins: the Android glue must use exactly this logic ---

    private fun readSource(relative: String): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/$relative"),
    ).first { it.exists() }.readText()

    @Test
    fun androidGlueDelegatesToThePureLogic() {
        val glue = readSource("FlashSms.kt")
        assertTrue("isFlash must delegate to FlashSmsLogic", glue.contains("FlashSmsLogic.isFlash"))
        assertTrue(
            "show must decide show-vs-store through FlashSmsLogic",
            glue.contains("FlashSmsLogic.decide"),
        )
        assertTrue(
            "show must fall back to storing when it cannot show (permission check)",
            glue.contains("Manifest.permission.POST_NOTIFICATIONS"),
        )
        assertTrue(
            "the flash notice is the only copy: it must not auto-cancel away",
            glue.contains("setAutoCancel(false)") && glue.contains("setOngoing(true)"),
        )
    }

    @Test
    fun flashIsClassifiedInReceiverAndShownAfterScreeningInDelivery() {
        val intake = readSource("SmsCompleteMessageIntake.kt")
        assertTrue(
            "receiver only classifies flash, it must not show-and-return",
            intake.contains("flashIntent = FlashSms.isFlash(intent)") &&
                !intake.contains("FlashSms.show(context, intent)"),
        )
        assertTrue(
            "worker must dispatch flash-aware delivery",
            intake.contains("if (flashIntent) flashDelivery(context, complete, true)"),
        )
        val runtime = readSource("AndroidSmsDeliveryRuntime.kt")
        val screening = runtime.indexOf("screenIncomingSms(context, complete)")
        val shown = runtime.indexOf("FlashSms.showText(context, display, complete.message.body)")
        val durable = runtime.indexOf("DurableSmsDelivery(", shown)
        assertTrue("screening must run before any flash is shown", screening >= 0 && shown > screening)
        assertTrue(
            "a shown flash returns before the durable store path",
            durable > shown && runtime.substring(shown, durable).contains("return"),
        )
        assertTrue(
            "a shown flash records its terminal",
            runtime.contains("SmsRxCode.FLASH_DISPLAYED"),
        )
    }
}
