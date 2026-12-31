package org.evensteven.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.evensteven.phone.ui.components.HeldTextDialog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HeldTextDialogScrollTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun longBodyScrollsToItsFinalLineWhileDiscardStaysReachable() {
        val finalLine = "Final message line remains readable."
        val body = ((1..80).map { "Message line $it" } + finalLine).joinToString("\n")
        var discarded = 0

        composeRule.setContent {
            MaterialTheme {
                HeldTextDialog(
                    sender = "Example sender",
                    body = body,
                    reason = "Carrier store unavailable",
                    trace = null,
                    onReport = {},
                    onCopyText = {},
                    onDiscard = { discarded++ },
                )
            }
        }

        composeRule.onNodeWithText(finalLine).assertIsNotDisplayed().performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("held_text_discard").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, discarded) }
    }

    @Test
    fun refusedTextRepeatsItsNoticeAndClaimsNothingElse() {
        composeRule.setContent {
            MaterialTheme {
                HeldTextDialog(
                    sender = "", body = "", reason = "Phone storage is full\nAndroid code 3", trace = "time",
                    onReport = {}, onCopyText = {}, onDiscard = {},
                )
            }
        }

        composeRule.onNodeWithText("Phone storage is full").assertIsDisplayed()
        composeRule.onNodeWithText("Android code 3").assertIsDisplayed()
        composeRule.onNodeWithText("Close").assertIsDisplayed()
        composeRule.onNodeWithText("From:", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Android gave no reason").assertDoesNotExist()
        composeRule.onNodeWithTag("held_text_copy_text").assertDoesNotExist()
    }

    @Test
    fun moreInfoGivesWayToTheDetailsAndTheReport() {
        composeRule.setContent {
            MaterialTheme {
                HeldTextDialog(
                    sender = "Example sender", body = "hello", reason = "", trace = "Time: now",
                    onReport = {}, onCopyText = {}, onDiscard = {},
                )
            }
        }

        composeRule.onNodeWithText("Android gave no reason").assertIsDisplayed()
        composeRule.onNodeWithText("Report a problem").assertDoesNotExist()
        composeRule.onNodeWithTag("held_text_more_info").performClick()
        composeRule.onNodeWithText("Time: now").assertIsDisplayed()
        composeRule.onNodeWithText("Report a problem").assertIsDisplayed()
        composeRule.onNodeWithTag("held_text_more_info").assertDoesNotExist()
    }
}
