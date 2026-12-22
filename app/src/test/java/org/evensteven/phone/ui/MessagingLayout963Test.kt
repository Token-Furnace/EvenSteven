package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingLayout963Test {
    private fun source(path: String) = File("src/main/java/org/evensteven/phone/$path").readText()

    @Test
    fun navLabelsStopGrowingAtTheCap() {
        assertEquals(1.0f, navLabelFontScale(1.0f), 0f)
        assertEquals(NAV_LABEL_MAX_FONT_SCALE, navLabelFontScale(2.0f), 0f)
        assertTrue(source("ui/MainActivity.kt").contains("NavLabelFontScale {"))
    }

    @Test
    fun newMessageDialogScrolls() {
        assertTrue(source("ui/messages/MessagesNewMessageDialog.kt").contains("verticalScroll("))
    }

    @Test
    fun textSendErrorsNeverTalkAboutACall() {
        val tab = source("ui/messages/MessagesTab.kt")
        val send = source("service/UnifiedCallCoordinator.kt")
            .substringAfter("fun sendSipMessage(").substringBefore("fun sendPictures(")
        assertFalse(tab.contains("R.string.route_err_"))
        assertFalse(send.contains("R.string.route_err_"))
    }
}
