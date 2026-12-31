package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #757 item 1 production-UI pins: the refused-text bubble offers copying the
 * provider's exact words through the existing Copy label, keeps Rejected and
 * Retry, and takes no copy action when the provider sent no words. Behavioural
 * Compose test infra does not exist in this repo (no Robolectric;
 * ui-test-junit4 is androidTest-only), so the shipped UI is pinned in source
 * the way InCallWaitingCardLockedScreenTest pins its locked-screen chain.
 */
class ProviderWordsCopyUiPinsTest {

    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun source(path: String) = File(main, "java/org/evensteven/phone/$path").readText()

    private fun count(hay: String, needle: String) = hay.split(needle).size - 1

    @Test
    fun bubbleOffersCopyOnlyForProviderWordsThroughTheExistingCopyLabel() {
        val bubble = source("ui/messages/MessagesConversation.kt")
        assertTrue(bubble.contains("providerWordsOrNull(item)?.let { words ->"))
        assertTrue(bubble.contains("onCopyProviderWords(words)"))
        assertTrue(bubble.contains("messages_message_copy_provider_words"))
        assertTrue(
            "the existing Copy label is reused, no new wording",
            bubble.contains("R.string.contact_action_copy")
        )
        assertTrue(bubble.contains("Icons.Rounded.ContentCopy"))
        assertTrue(count(bubble, "messages_message_copy_provider_words") == 1)
    }

    @Test
    fun rejectedStatusAndRetryStay() {
        val bubble = source("ui/messages/MessagesConversation.kt")
        assertTrue(bubble.contains("R.string.msg_status_rejected"))
        assertTrue(bubble.contains("onClick = onRetry"))
        assertTrue(bubble.contains("R.string.retry_button"))
    }

    @Test
    fun callbackWiresClipboardVerbatimWithTheExistingToast() {
        val tab = source("ui/messages/MessagesTab.kt")
        assertTrue(tab.contains("onCopyProviderWords = { words ->"))
        assertTrue(tab.contains("ClipData.newPlainText(\"SIP Message\", words)"))
        assertTrue(tab.contains("R.string.messages_copied"))
    }

    @Test
    fun noNewWordingStringsAreAdded() {
        val strings = File(main, "res/values/strings.xml").readText()
        assertFalse(strings.contains("provider_words_copy"))
        assertFalse(strings.contains("copy_provider_words"))
    }
}