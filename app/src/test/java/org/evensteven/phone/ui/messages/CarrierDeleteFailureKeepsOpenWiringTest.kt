package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1014: a SIM deletion that fails must say so and leave the thread
 * on screen — the close/remove path runs only after the deletion itself
 * succeeded, never before it settles.
 */
class CarrierDeleteFailureKeepsOpenWiringTest {

    private val source = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun failedThreadDeleteNeverClosesTheSheetBeforeItSettles() {
        val region = source
            .substringAfter("onDeleteThread = {")
            .substringBefore("onActiveThreadChanged")
        val carrier = region.substringAfter("} else {")
        assertTrue("carrier thread delete must run through deleteCarrierTexts", carrier.contains("deleteCarrierTexts("))
        assertTrue(
            "the sheet may close only inside the success callback",
            carrier.contains("onDeleted = {")
        )
        assertTrue(
            "closeMessageThread must sit inside onDeleted, after it opens",
            carrier.indexOf("onDeleted = {") < carrier.indexOf("closeMessageThread()")
        )
        assertEquals(
            "exactly one sheet close inside the carrier branch, the success one",
            1,
            carrier.split("closeMessageThread()").size - 1
        )
    }

    @Test
    fun failedConversationDeleteNeverClosesBeforeItSettles() {
        val region = source
            .substringAfter("onDeleteConversation = {")
            .substringBefore("onComposeNew")
        val carrier = region.substringAfter("} else {")
        assertTrue("carrier conversation delete must run through deleteCarrierTexts", carrier.contains("deleteCarrierTexts("))
        assertTrue(
            "the close may run only inside the success callback",
            carrier.contains("onDeleted = {")
        )
        assertTrue(
            "onConversationDeleted must sit inside onDeleted, after it opens",
            carrier.indexOf("onDeleted = {") < carrier.indexOf("onConversationDeleted(key)")
        )
    }

    @Test
    fun theFailureToastRunsOnlyOnTheFailureBranchOfTheHelper() {
        val helper = source.substringAfter("private fun deleteCarrierTexts(")
        assertTrue(helper.contains("Thread {"))
        assertTrue("success must run the close path", helper.contains("if (done) {"))
        assertTrue(
            "onDeleted may run only when done",
            helper.substringAfter("if (done) {").contains("onDeleted()")
        )
        assertTrue(
            "the failure toast must sit on the else branch",
            helper.indexOf("R.string.messages_delete_failed") > helper.indexOf("} else {")
        )
    }
}
