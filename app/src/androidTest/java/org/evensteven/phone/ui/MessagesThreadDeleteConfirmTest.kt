package org.evensteven.phone.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.ui.messages.RegistrationKind
import org.evensteven.phone.ui.messages.ThreadConversation
import org.evensteven.phone.ui.messages.ThreadList
import org.evensteven.phone.ui.messages.ThreadListItemUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Issue #962: both whole-conversation trash taps (sheet header and thread
 * list row) must ask first. The confirmation names the conversation,
 * Cancel (and dismiss) never deletes, and only the explicit Delete button
 * calls through — exactly once. Same minimal-host pattern as
 * SipAccountCardDeleteConfirmTest (no MainActivity launch).
 */
class MessagesThreadDeleteConfirmTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun threadItem() = ThreadListItemUi(
        threadKey = "acc-1|alice@pbx.local",
        accountId = "acc-1",
        remoteAddress = "alice@pbx.local",
        remoteDisplayName = "Alice",
        title = "Alice",
        preview = "hello",
        initial = "A",
        unreadCount = 0,
        timestampMs = 1_000L,
        accountLabel = "SIP",
        registrationKind = RegistrationKind.REGISTERED,
    )

    @Test
    fun headerTrashTapAsksFirstCancelKeepsThreadConfirmDeletes() {
        var deleteCount = 0
        composeRule.setContent {
            MaterialTheme {
                Column {
                    ThreadConversation(
                        title = "Alice",
                        headerSubtitle = "SIP • alice@pbx.local",
                        registrationKind = RegistrationKind.REGISTERED,
                        bannerText = null,
                        canCall = false,
                        items = emptyList(),
                        listState = rememberLazyListState(),
                        isOnline = true,
                        onCall = {},
                        onDeleteThread = { deleteCount++ },
                        onLongPressMessage = {},
                        onRetryMessage = {},
                    )
                }
            }
        }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val message = ctx.getString(R.string.messages_delete_conversation_message, "Alice")

        // Header trash tap only opens the confirmation naming the conversation.
        composeRule.onNodeWithTag("messages_thread_header_delete_button").performClick()
        composeRule.onNodeWithText(message).assertExists()
        assertEquals("nothing may be deleted before confirmation", 0, deleteCount)

        // Cancel is the safe default: dialog closes, thread kept.
        composeRule.onNodeWithTag("messages_delete_conversation_cancel_button").performClick()
        composeRule.waitUntil("dialog must be gone after Cancel", 5_000) {
            composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isEmpty()
        }
        assertEquals("Cancel must not delete", 0, deleteCount)

        // Explicit confirm deletes exactly this thread, once.
        composeRule.onNodeWithTag("messages_thread_header_delete_button").performClick()
        waitUntilDeleteConfirmEnabled()
        composeRule.onNodeWithTag("messages_delete_conversation_confirm_button").performClick()
        assertEquals(1, deleteCount)
    }

    @Test
    fun listRowTrashTapAsksFirstCancelKeepsThreadConfirmDeletes() {
        val deleted = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                ThreadList(
                    items = listOf(threadItem()),
                    listState = rememberLazyListState(),
                    previousNewestKey = remember { mutableStateOf<String?>(null) },
                    hasEnabledSip = true,
                    onOpen = { _, _ -> },
                    onDeleteConversation = { deleted += it },
                    onComposeNew = {},
                )
            }
        }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val message = ctx.getString(R.string.messages_delete_conversation_message, "Alice")

        // List-row trash tap only opens the confirmation naming the conversation.
        composeRule.onNodeWithTag("messages_thread_delete_button").performClick()
        composeRule.onNodeWithText(message).assertExists()
        assertTrue("nothing may be deleted before confirmation", deleted.isEmpty())

        // Cancel is the safe default: dialog closes, thread kept.
        composeRule.onNodeWithTag("messages_delete_conversation_cancel_button").performClick()
        composeRule.waitUntil("dialog must be gone after Cancel", 5_000) {
            composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isEmpty()
        }
        assertTrue("Cancel must not delete", deleted.isEmpty())

        // Explicit confirm deletes exactly this thread, once.
        composeRule.onNodeWithTag("messages_thread_delete_button").performClick()
        waitUntilDeleteConfirmEnabled()
        composeRule.onNodeWithTag("messages_delete_conversation_confirm_button").performClick()
        assertEquals(listOf("acc-1|alice@pbx.local"), deleted)
    }

    /**
     * #1133/#1134: the shared dialog gates its Delete button until the
     * count/role facts load (`enabled = facts != null`,
     * MessagesConversation.kt confirmButton), so the tap must wait for the
     * button instead of racing the dialog's first frame.
     */
    private fun waitUntilDeleteConfirmEnabled() {
        composeRule.waitUntil(
            "messages_delete_conversation_confirm_button must be enabled once the delete facts load",
            5_000
        ) {
            composeRule.onAllNodes(hasTestTag("messages_delete_conversation_confirm_button") and isEnabled())
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }
}
