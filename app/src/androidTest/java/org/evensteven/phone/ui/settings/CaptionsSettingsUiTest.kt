package org.evensteven.phone.ui.settings

import androidx.compose.ui.test.assertIsSelected
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.CaptionSpeed
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** #834: consent before captions, and the reason why SIM lines have none. */
class CaptionsSettingsUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun simRow_infoButton_explainsWhy_andCloses() {
        composeRule.setContent { MaterialTheme { CaptionsSimLineRows(listOf("SIM 1")) } }

        composeRule.onNodeWithContentDescription(
            context.getString(R.string.captions_sim_info_description, "SIM 1")
        ).performClick()
        composeRule.onNodeWithText(context.getString(R.string.captions_sim_info_body)).assertIsDisplayed()
        composeRule.onNodeWithTag("settings_captions_sim_reason_close").performClick()
        composeRule.onAllNodesWithTag("settings_captions_sim_reason").assertCountEquals(0)
    }

    @Test
    fun simRow_tapOnRow_explainsWhy() {
        composeRule.setContent { MaterialTheme { CaptionsSimLineRows(listOf("SIM 1", "SIM 2")) } }

        composeRule.onNodeWithTag("settings_captions_sim_row_1").performClick()
        composeRule.onNodeWithTag("settings_captions_sim_reason").assertIsDisplayed()
    }

    @Test
    fun consent_showsDownloadSizeOnlyWhenNeeded_andConfirms() {
        var confirmed = 0
        composeRule.setContent {
            MaterialTheme {
                CaptionsConsentDialog(downloadNeeded = true, onConfirm = { confirmed++ }, onDismiss = {})
            }
        }

        composeRule.onNodeWithText(
            context.getString(R.string.captions_download_size, CAPTIONS_MODEL_MB)
        ).assertExists()
        composeRule.onNodeWithTag("settings_captions_consent_confirm").performClick()
        assertEquals(1, confirmed)
    }

    private fun slowSettings(
        choice: SlowPhoneCaptions,
        pending: Int,
        calls: MutableList<String>,
        speed: CaptionSpeed = CaptionSpeed.SLOW,
    ) = composeRule.setContent {
        MaterialTheme {
            SlowPhoneCaptionsSettings(
                speed = speed,
                choice = choice,
                pendingAudio = pending,
                onChoose = { calls += it.name },
                onDeleteSavedAudio = { calls += "delete" },
                onCheckAgain = { calls += "check" },
            )
        }
    }

    @Test
    fun slowPhone_leavingMySideLater_confirmsBeforeDeletingWaitingAudio() {
        val calls = mutableListOf<String>()
        slowSettings(SlowPhoneCaptions.MY_SIDE_LATER, pending = 2, calls = calls)

        composeRule.onNodeWithTag("settings_slow_captions_my_side_later").assertIsSelected()
        composeRule.onNodeWithTag("settings_slow_captions_off").performClick()
        composeRule.onNodeWithTag("settings_slow_captions_confirm_cancel").performClick()
        assertEquals(emptyList<String>(), calls)

        composeRule.onNodeWithTag("settings_slow_captions_off").performClick()
        composeRule.onNodeWithTag("settings_slow_captions_confirm_delete").performClick()
        assertEquals(listOf("OFF", "delete"), calls)
    }

    @Test
    fun slowPhone_nothingWaiting_changesAtOnce_andHasNoDeleteButton() {
        val calls = mutableListOf<String>()
        slowSettings(SlowPhoneCaptions.ASK, pending = 0, calls = calls, speed = CaptionSpeed.UNKNOWN)

        composeRule.onNodeWithText(context.getString(R.string.caption_speed_unknown)).assertIsDisplayed()
        composeRule.onAllNodesWithTag("settings_slow_captions_delete").assertCountEquals(0)
        composeRule.onNodeWithTag("settings_slow_captions_other_person_only").performClick()
        composeRule.onNodeWithTag("settings_caption_speed_check").performClick()
        assertEquals(listOf("OTHER_PERSON_ONLY", "check"), calls)
    }

    @Test
    fun slowPhone_deleteSavedAudio_keepsTheChoice() {
        val calls = mutableListOf<String>()
        slowSettings(SlowPhoneCaptions.MY_SIDE_LATER, pending = 1, calls = calls)

        composeRule.onNodeWithTag("settings_slow_captions_delete").performClick()
        composeRule.onNodeWithTag("settings_slow_captions_confirm_delete").performClick()
        assertEquals(listOf("delete"), calls)
    }
}
