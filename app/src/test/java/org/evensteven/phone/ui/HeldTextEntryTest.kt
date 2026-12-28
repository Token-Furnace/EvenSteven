package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldTextEntryTest {
    private fun source(path: String) = File("src/main/$path").readText()

    @Test
    fun onlyTheInternalEntryCounts() {
        assertTrue(openedAsHeldText(HELD_TEXT_ENTRY))
        assertFalse(openedAsHeldText("org.evensteven.phone.ui.MainActivity"))
        assertFalse(openedAsHeldText(null))
    }

    @Test
    fun theEntryIsNotOpenToOtherApps() {
        val alias = source("AndroidManifest.xml").substringAfter("<activity-alias").substringBefore("/>")
        assertTrue(alias.contains("android:name=\".ui.HeldTextEntry\""))
        assertTrue(alias.contains("android:exported=\"false\""))
        assertTrue(alias.contains("android:targetActivity=\".ui.MainActivity\""))
    }

    @Test
    fun mainScreenChecksTheEntryAndNoticesUseIt() {
        val main = source("java/org/evensteven/phone/ui/MainActivity.kt")
        assertEquals(1, Regex("getBooleanExtra\\(EXTRA_OPEN_HELD_TEXT").findAll(main).count())
        assertTrue(main.contains("if (openedAsHeldText(intent?.component?.className) && intent?.getBooleanExtra(EXTRA_OPEN_HELD_TEXT"))
        listOf("HeldTextPopup.kt", "SmsReceptionAlert.kt").forEach {
            assertTrue(it, source("java/org/evensteven/phone/sms/eligibility/$it").contains("heldTextIntent(context)"))
        }
    }
}
