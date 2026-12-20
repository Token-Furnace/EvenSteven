package org.evensteven.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.settings.SipAccountCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Issue #49: the line-delete trash tap must ask first. The confirmation
 * names the line, Cancel (and dismiss) never deletes, and only the
 * explicit Delete button calls through. Same minimal-host pattern as
 * SemanticsRegressionTest (no MainActivity launch).
 */
class SipAccountCardDeleteConfirmTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun account() = SipAccount(
        id = "acc-business",
        displayName = "Business",
        username = "6012",
        password = "secret",
        domain = "pbx.example.com",
    )

    @Test
    fun trashTapAsksFirstCancelKeepsLineConfirmDeletes() {
        val deleted = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                SipAccountCard(
                    acc = account(),
                    status = null,
                    onToggle = { _, _ -> },
                    onEditClick = {},
                    onDeleteClick = { deleted += it },
                )
            }
        }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val deleteText = ctx.getString(R.string.delete)
        val cancelText = ctx.getString(R.string.cancel)
        val message = ctx.getString(R.string.delete_line_message, "Business")

        // Trash tap only opens the confirmation naming the line.
        composeRule.onNodeWithContentDescription(deleteText).performClick()
        composeRule.onNodeWithText(message).assertExists()
        assertTrue("nothing may be deleted before confirmation", deleted.isEmpty())

        // Cancel is the safe default: dialog closes, line kept.
        composeRule.onNodeWithText(cancelText).performClick()
        assertTrue(
            "dialog must be gone after Cancel",
            composeRule.onNodeWithText(message).fetchSemanticsNode() == null
        )
        assertTrue("Cancel must not delete", deleted.isEmpty())

        // Explicit confirm deletes exactly this line, once.
        composeRule.onNodeWithContentDescription(deleteText).performClick()
        composeRule.onNodeWithText(deleteText).performClick()
        assertEquals(listOf("acc-business"), deleted)
    }
}
