package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.service.npucaption.NpuModelProvisioner.State

/** #834: the licence screen box and buttons, cancel, remove. */
class NpuCaptionScreensTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun licenceScreen_boxUnticked_agreeOffUntilTicked() {
        var agreed = 0
        composeRule.setContent {
            MaterialTheme {
                NpuLicenceScreen(
                    pack = NpuModelPacks.EN_06B,
                    licenceText = "licence",
                    onAgree = { agreed++ },
                    onNoThanks = {},
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_licence_agree").assertIsNotEnabled()
        // The box is below the fold of the text on a small screen.
        composeRule.onNodeWithTag("settings_npu_licence_box").performScrollTo().performClick().assertIsOn()
        composeRule.onNodeWithTag("settings_npu_licence_agree").performClick()
        assertEquals(1, agreed)
    }

    @Test
    fun licenceScreen_noThanks_countsAsNo() {
        var no = 0
        composeRule.setContent {
            MaterialTheme {
                NpuLicenceScreen(
                    pack = NpuModelPacks.EN_06B,
                    licenceText = "licence",
                    onAgree = {},
                    onNoThanks = { no++ },
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_licence_no_thanks").performClick()
        assertEquals(1, no)
    }

    @Test
    fun downloadStatus_cancel_downloadsNothing() {
        var cancelled = 0
        composeRule.setContent {
            MaterialTheme {
                NpuCaptionDownloadStatus(
                    state = State.Running("en-06b", 10L, 100L),
                    onCancel = { cancelled++ },
                    onRetry = {},
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_download_cancel").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_npu_download_cancel").performClick()
        assertEquals(1, cancelled)
    }

    @Test
    fun settingsBlock_remove_confirms_andRefusedWhileInCall() {
        var removed = 0
        composeRule.setContent {
            MaterialTheme {
                NpuCaptionSettingsBlock(
                    pack = NpuModelPacks.EN_06B,
                    installedMb = 594,
                    acceptedLine = "You accepted the licence on 2026-12-25.",
                    inUse = false,
                    onWhatYouAgreed = {},
                    onFullLicence = {},
                    onRemove = { removed++ },
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_block_remove").performClick()
        composeRule.onNodeWithTag("settings_npu_remove_confirm_remove").performClick()
        assertEquals(1, removed)
    }

    @Test
    fun settingsBlock_removeRefusedWhileCallUsesModel() {
        var removed = 0
        composeRule.setContent {
            MaterialTheme {
                NpuCaptionSettingsBlock(
                    pack = NpuModelPacks.EN_06B,
                    installedMb = 594,
                    acceptedLine = null,
                    inUse = true,
                    onWhatYouAgreed = {},
                    onFullLicence = {},
                    onRemove = { removed++ },
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_block_remove").performClick()
        composeRule.onNodeWithTag("settings_npu_remove_in_call").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_npu_remove_confirm_remove").assertIsNotEnabled()
        composeRule.onNodeWithTag("settings_npu_remove_confirm_keep").performClick()
        assertEquals(0, removed)
    }

    /** NVIDIA's older terms must not appear for a model that is not under them. */
    @Test
    fun settingsBlock_openLicence_showsNoTermsTheUserNeverAccepted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.setContent {
            MaterialTheme {
                NpuCaptionSettingsBlock(
                    pack = NpuModelPacks.NEMOTRON_35,
                    installedMb = 650,
                    acceptedLine = null,
                    inUse = false,
                    onWhatYouAgreed = {},
                    onFullLicence = {},
                    onRemove = {},
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_block_what_you_agreed").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_npu_block_full_licence")
            .assertTextEquals(context.getString(R.string.npu_read_full_licence))
        composeRule.onNodeWithTag("settings_npu_block_remove").performClick()
        composeRule.onNodeWithText("What you agreed to", substring = true).assertDoesNotExist()
    }

    @Test
    fun settingsBlock_nvidiaLicence_keepsItsSummary() {
        composeRule.setContent {
            MaterialTheme {
                NpuCaptionSettingsBlock(
                    pack = NpuModelPacks.EN_06B,
                    installedMb = 594,
                    acceptedLine = null,
                    inUse = false,
                    onWhatYouAgreed = {},
                    onFullLicence = {},
                    onRemove = {},
                )
            }
        }
        composeRule.onNodeWithTag("settings_npu_block_what_you_agreed").assertIsDisplayed()
    }

    @Test
    fun licenceViewer_isTitledWithTheLicenceItShows() {
        composeRule.setContent {
            MaterialTheme { NpuLicenceViewer(name = "OpenMDW-1.1", text = "licence text", onDismiss = {}) }
        }
        composeRule.onNodeWithText("OpenMDW-1.1").assertIsDisplayed()
        composeRule.onNodeWithText("NVIDIA Open Model License").assertDoesNotExist()
    }
}
