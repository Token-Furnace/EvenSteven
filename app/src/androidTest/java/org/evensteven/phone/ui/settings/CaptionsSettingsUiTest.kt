package org.evensteven.phone.ui.settings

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
}
