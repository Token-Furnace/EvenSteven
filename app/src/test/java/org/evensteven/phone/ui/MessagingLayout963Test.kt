package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingLayout963Test {
    private fun source(path: String) = File("src/main/java/org/evensteven/phone/$path").readText()

    @Test
    fun newMessageDialogScrolls() {
        assertTrue(source("ui/messages/MessagesNewMessageDialog.kt").contains("verticalScroll("))
    }
}
