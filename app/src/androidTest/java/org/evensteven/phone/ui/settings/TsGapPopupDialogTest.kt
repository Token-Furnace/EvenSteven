package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The known security-gap popup before built-in Tailscale turns on: exact words, three buttons. */
class TsGapPopupDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var views = 0
    private var cancels = 0
    private var turnOns = 0

    private fun open() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val title = ctx.getString(R.string.ts_gap_popup_title)
        val message = ctx.getString(R.string.ts_gap_popup_message)
        composeRule.setContent {
            MaterialTheme {
                TsGapPopupDialog(
                    onView = { views += 1 },
                    onCancel = { cancels += 1 },
                    onTurnOn = { turnOns += 1 }
                )
            }
        }
        composeRule.onNodeWithText(title).assertExists()
        composeRule.onNodeWithText(message, substring = true).assertExists()
    }

    @Test
    fun showsApprovedWordsAndThreeButtons() {
        open()
        composeRule.onNodeWithTag("ts_gap_view").assertExists()
        composeRule.onNodeWithTag("ts_gap_cancel").assertExists()
        composeRule.onNodeWithTag("ts_gap_turn_on").assertExists()
    }

    @Test
    fun viewButtonFiresViewOnly() {
        open()
        composeRule.onNodeWithTag("ts_gap_view").performClick()
        assertEquals(1, views)
        assertEquals(0, cancels)
        assertEquals(0, turnOns)
    }

    @Test
    fun cancelButtonLeavesItOff() {
        open()
        composeRule.onNodeWithTag("ts_gap_cancel").performClick()
        assertEquals(1, cancels)
        assertEquals(0, views)
        assertEquals(0, turnOns)
    }

    @Test
    fun turnOnButtonFiresTurnOn() {
        open()
        composeRule.onNodeWithTag("ts_gap_turn_on").performClick()
        assertEquals(1, turnOns)
        assertEquals(0, views)
        assertEquals(0, cancels)
    }
}
