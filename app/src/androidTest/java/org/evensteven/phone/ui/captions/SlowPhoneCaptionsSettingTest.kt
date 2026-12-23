package org.evensteven.phone.ui.captions

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** #834: the slow-phone row of the captions settings and its walkthrough dialog. */
class SlowPhoneCaptionsSettingTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val calls = mutableListOf<String>()
    private var enabled by mutableStateOf(true)

    private fun show(choice: SlowPhoneCaptions, waiting: Int = 0, speed: CaptionSpeed = CaptionSpeed.SLOW) =
        composeRule.setContent {
            MaterialTheme {
                SlowPhoneCaptionsSettings(
                    captionsEnabled = enabled,
                    speed = speed,
                    choice = choice,
                    pending = List(waiting) { CaptionDirection.FAR },
                    onChoose = { calls += it.name },
                    onDeleteSavedAudio = { calls += "delete" },
                    onCheckAgain = { calls += "check" },
                )
            }
        }

    private fun tap(tag: String) = composeRule.onNodeWithTag(tag).performScrollTo().performClick()

    @Test
    fun row_saysTheChoice_andOpensTheWalkthrough() {
        show(SlowPhoneCaptions.THEIR_SIDE_LATER)

        composeRule.onNodeWithTag("settings_slow_captions_choice", useUnmergedTree = true)
            .assertTextEquals(context.getString(R.string.slow_captions_now_their_later))
        composeRule.onAllNodesWithTag("settings_slow_walk").assertCountEquals(0)
        composeRule.onNodeWithTag("settings_slow_captions_row").performClick()
        composeRule.onNodeWithTag("settings_slow_walk").assertIsDisplayed()
        tap("slow_walk_dismiss")
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun leavingASavingChoice_confirmsBeforeDeletingWaitingAudio() {
        show(SlowPhoneCaptions.THEIR_SIDE_LATER, waiting = 2)

        composeRule.onNodeWithTag("settings_slow_captions_row").performClick()
        tap("slow_walk_off")
        composeRule.onNodeWithTag("settings_slow_captions_confirm_cancel").performClick()
        assertEquals(emptyList<String>(), calls)

        composeRule.onNodeWithTag("settings_slow_captions_row").performClick()
        tap("slow_walk_off")
        composeRule.onNodeWithTag("settings_slow_captions_confirm_delete").performClick()
        assertEquals(listOf("OFF", "delete"), calls)
    }

    @Test
    fun deleteSavedAudio_keepsTheChoice() {
        show(SlowPhoneCaptions.MY_SIDE_LATER, waiting = 1)

        composeRule.onNodeWithTag("settings_slow_captions_delete").performClick()
        composeRule.onNodeWithTag("settings_slow_captions_confirm_delete").performClick()
        assertEquals(listOf("delete"), calls)
    }

    @Test
    fun turningCaptionsOn_onASlowPhoneWithoutAnswer_asksThere() {
        enabled = false
        show(SlowPhoneCaptions.ASK)
        composeRule.onAllNodesWithTag("settings_slow_walk").assertCountEquals(0)

        composeRule.runOnIdle { enabled = true }
        composeRule.onNodeWithTag("settings_slow_walk").assertIsDisplayed()
        assertEquals(emptyList<String>(), calls)
    }
}
