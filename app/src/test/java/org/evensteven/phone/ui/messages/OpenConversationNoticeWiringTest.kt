package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1155: a conversation left open behind Home or the lock screen is not on screen, so its new
 * texts give a notice and stay unread. The behaviour itself is tested on a device in
 * MessagingUiStateTest.openConversationIsOnScreenOnlyWhileTheActivityIsStarted.
 */
class OpenConversationNoticeWiringTest {

    private fun source(name: String) = listOf(
        File("src/main/java/org/evensteven/phone/$name"),
        File("app/src/main/java/org/evensteven/phone/$name"),
    ).first { it.exists() }.readText()

    @Test
    fun theOpenThreadFollowsTheActivityNotOnlyTheComposition() {
        val tab = source("ui/messages/MessagesTab.kt")
        val effect = tab.substringAfter("LifecycleStartEffect(conversation.threadKey) {", "")
            .substringBefore("\n    }")
        assertTrue(effect.contains("onActiveThreadChanged(conversation.threadKey)"))
        assertTrue(effect.contains("onStopOrDispose { onActiveThreadChanged(null) }"))
        assertEquals(2, Regex("""onActiveThreadChanged\(""").findAll(tab).count())
    }

    @Test
    fun comingBackReadsTheThreadAndTakesItsNoticeAway() {
        val shown = source("ui/MainActivity.kt")
            .substringAfter("onActiveThreadChanged = { openKey ->").substringBefore("onDismiss =")
        assertTrue(shown.contains("activeMessageThreadKey = openKey"))
        assertTrue(shown.contains("voipMessageRepository.markThreadRead(openKey)"))
        assertTrue(shown.contains("cancelIncomingMessageNotification(app, openKey)"))
        assertFalse(shown.contains("notify("))
    }
}
