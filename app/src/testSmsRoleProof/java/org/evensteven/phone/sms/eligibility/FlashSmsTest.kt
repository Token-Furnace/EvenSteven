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
    }

    @Test
    fun intakeShowsFlashBeforeAnyStoreAndOtherwiseFallsThrough() {
        val intake = readSource("SmsCompleteMessageIntake.kt")
        val branch = intake.indexOf("FlashSms.isFlash(intent) && FlashSms.show(context, intent)")
        assertTrue("intake must have the flash branch", branch >= 0)
        val worker = intake.indexOf("deliveryWorker.execute", branch)
        assertTrue("flash branch must sit before the worker/store path", worker > branch)
        assertTrue(
            "a shown flash text returns without storing",
            intake.substring(branch, worker).contains("return"),
        )
    }
}
