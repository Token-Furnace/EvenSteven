package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #962: deleting a whole conversation must be a two-step action from
 * BOTH entry points (sheet-header trash and thread-list-row trash). The
 * trash tap only opens a confirmation dialog naming the conversation
 * (Cancel/dismiss is the safe default and never deletes); the existing
 * delete callback runs only from the dialog's explicit Delete button.
 *
 * Host source guard in the SipAccountDeleteConfirmGuardTest pattern: the
 * composables need a Compose/Android runtime, and the behavioral click-path
 * test lives in androidTest (MessagesThreadDeleteConfirmTest).
 */
class MessagesThreadDeleteConfirmGuardTest {
    private fun source(path: String): String = listOf(
        File(path),
        File("app/$path")
    ).first { it.exists() }.readText()

    private val conversationSource: String =
        source("src/main/java/org/evensteven/phone/ui/messages/MessagesConversation.kt")
    private val threadListSource: String =
        source("src/main/java/org/evensteven/phone/ui/messages/MessagesThreadList.kt")

    @Test
    fun headerTrashTapOnlyOpensConfirmationNeverDeletesDirectly() {
        assertTrue(
            "header trash tap must not call onDeleteThread directly",
            !conversationSource.contains("onClick = onDeleteThread")
        )
        assertTrue(
            "header trash tap must open the confirmation dialog state",
            conversationSource.contains("onClick = { showDeleteConfirm = true }")
        )
        assertEquals(
            "exactly one onDeleteThread() call site may exist (the confirm action)",
            1,
            conversationSource.split("onDeleteThread()").size - 1
        )
        assertTrue(
            "dismissing the header confirmation must only close it",
            conversationSource.contains("onDismiss = { showDeleteConfirm = false }")
        )
    }

    @Test
    fun listRowTrashTapOnlyOpensConfirmationNeverDeletesDirectly() {
        assertTrue(
            "list-row trash tap must not call onDeleteConversation directly",
            !threadListSource.contains("onDelete = { onDeleteConversation(item.threadKey) }")
        )
        assertTrue(
            "list-row trash tap must select the row for confirmation",
            threadListSource.contains("onDelete = { pendingDelete = item }")
        )
        assertEquals(
            "exactly one onDeleteConversation(pending.threadKey) call site may exist " +
                "(the confirm action)",
            1,
            threadListSource.split("onDeleteConversation(pending.threadKey)").size - 1
        )
        val confirm = threadListSource.substringAfter("pendingDelete?.let")
        assertTrue(
            "list confirmation must use the shared conversation dialog",
            confirm.contains("DeleteConversationConfirmDialog(")
        )
        assertTrue(
            "list confirmation must name the pending row",
            confirm.contains("conversationTitle = pending.title")
        )
        assertTrue(
            "dismissing the list confirmation must only clear the pending row",
            confirm.contains("onDismiss = { pendingDelete = null }")
        )
    }

    @Test
    fun sharedDialogNamesConversationOffersCancelAndDeletesOnlyOnConfirm() {
        val dialog = conversationSource.substringAfter("fun DeleteConversationConfirmDialog")
        assertTrue("confirmation must be an AlertDialog", dialog.contains("AlertDialog("))
        assertTrue(
            "dialog title must name the conversation deletion",
            dialog.contains("R.string.messages_delete_conversation_title")
        )
        assertTrue(
            "dialog body must name the conversation being deleted",
            dialog.contains("R.string.messages_delete_conversation_message")
        )
        assertTrue("dialog must offer Cancel as the safe default", dialog.contains("R.string.cancel"))
        assertTrue("dialog must offer an explicit Delete", dialog.contains("R.string.delete"))
        assertTrue(
            "dismissing (back/outside) must only close the dialog",
            dialog.contains("onDismissRequest = onDismiss")
        )
    }

    @Test
    fun singleMessageDeleteStaysImmediateInsideLongPressActionDialog() {
        // #962 scope is whole-conversation deletion. Single-message delete is
        // already a deliberate two-step tap (long-press bubble -> action
        // dialog -> Delete message row, with its own Cancel), so it stays
        // immediate inside that dialog; see REPORT.md.
        val actionDialog = conversationSource.substringAfter("fun MessageActionDialog")
        assertTrue(
            "single-message delete row must stay wired to onDelete(item)",
            actionDialog.contains(".clickable { onDelete(item) }")
        )
    }
}
