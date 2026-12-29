package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertTrue(
            source("java/org/evensteven/phone/sms/eligibility/HeldTextPopup.kt")
                .contains("heldTextIntent(context, rowId)"),
        )
        assertTrue(
            source("java/org/evensteven/phone/sms/eligibility/SmsReceptionAlert.kt")
                .contains("heldTextIntent(context, rowId)"),
        )
    }

    /** The click must carry the id that was drawn, not ask which text is on top by then. */
    @Test
    fun discardIsBoundToTheRenderedRowAndHidesOnlyAfterTheDelete() {
        val main = source("java/org/evensteven/phone/ui/MainActivity.kt")
        assertTrue(main.contains("onDiscard = { heldDismiss(held) }"))
        val dismiss = main.substringAfter("heldDismiss = { shown ->").substringBefore("onReportHeld =")
        assertTrue(dismiss.contains("onHeldTextDiscarded("))
        assertTrue(dismiss.contains("removeHeldText(this@MainActivity, id, key, onGone)"))
        assertFalse(dismiss.contains(".popup("))
        assertTrue(main.contains("ifHeldTextStillKept(this, tapped.id, tapped.key) { heldTextTaps.ready(tap, tapped) }"))
    }

    /** Delay A's lookup, tap B, finish B, then A: B stays, and A comes after B's Discard. */
    @Test
    fun aSlowFirstTapDoesNotReplaceTheSecondText() {
        fun row(id: Long) = HeldTextRow("s", "b$id", "", "", id, "k$id")
        val a = row(-910_001L)
        val b = row(-910_002L)
        HeldTextLive.state.value = HeldTextLive.State()
        var tapped: HeldTextRow? = null
        val taps = HeldTextTaps { tapped = it }
        val tapA = taps.begin()
        val tapB = taps.begin()
        taps.ready(tapB, b)
        taps.ready(tapA, a)
        assertEquals(b, HeldTextLive.state.value.popup(tapped))
        HeldTextLive.remove(b.id)
        assertEquals(a, HeldTextLive.state.value.popup(tapped))
        // In order, the newer tap wins as before.
        taps.ready(taps.begin(), a)
        assertEquals(a, tapped)
        HeldTextLive.state.value = HeldTextLive.State()
    }

    @Test
    fun collidingRequestCodesKeepDistinctProductionIntentData() {
        val first = 1328909762L
        val second = 1153548565L
        val control = 1L
        assertEquals(("sms_held:" + first).hashCode(), ("sms_held:" + second).hashCode())
        assertNotEquals(("sms_held:" + first).hashCode(), ("sms_held:" + control).hashCode())

        val firstData = heldTextIntentData(first)
        val secondData = heldTextIntentData(second)
        val controlData = heldTextIntentData(control)
        assertNotEquals(firstData, secondData)
        assertNotEquals(firstData, controlData)
        assertNotEquals(secondData, controlData)

        val heldData = source("java/org/evensteven/phone/ui/HeldTextData.kt")
        val popup = source("java/org/evensteven/phone/sms/eligibility/HeldTextPopup.kt")
        assertTrue(heldData.contains("setData(Uri.parse(heldTextIntentData(rowId)))"))
        assertTrue(popup.contains("heldTextIntent(context, rowId).apply"))
    }

    @Test
    fun heldTextNoticesKeepEachRowsPendingIntentAndNotificationIndependent() {
        val popup = source("java/org/evensteven/phone/sms/eligibility/HeldTextPopup.kt")
        assertTrue(popup.contains("val tag = \"sms_held:\" + rowId"))
        assertTrue(popup.contains("val requestCode = tag.hashCode()"))
        assertTrue(popup.contains("PendingIntent.getActivity(\n            context,\n            requestCode,\n            heldTextIntent(context, rowId).apply"))
        assertTrue(popup.contains("manager.notify(tag, requestCode, builder.build())"))
        assertTrue(popup.contains("manager.cancel(tag, tag.hashCode())"))
    }

}
