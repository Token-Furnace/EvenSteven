package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import org.evensteven.phone.R
import org.evensteven.phone.appseam.AppSeamMoonshineStub
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.DialpadSkin
import androidx.compose.ui.test.assertIsSelected
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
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

    private fun hasClickLabel(label: String) = SemanticsMatcher("click=$label") { node ->
        node.config.getOrNull(SemanticsActions.OnClick)?.label == label
    }

    private fun slowSettings(
        choice: SlowPhoneCaptions,
        calls: MutableList<String>,
        speed: CaptionSpeed = CaptionSpeed.SLOW,
    ) = composeRule.setContent {
        MaterialTheme {
            SlowPhoneCaptionsSettings(
                speed = speed,
                choice = choice,
                onChoose = { calls += it.name },
                onCheckAgain = { calls += "check" },
            )
        }
    }

    @Test
    fun slowPhone_changesAtOnce() {
        val calls = mutableListOf<String>()
        slowSettings(SlowPhoneCaptions.ASK, calls = calls, speed = CaptionSpeed.UNKNOWN)

        composeRule.onNodeWithText(context.getString(R.string.caption_speed_unknown)).assertIsDisplayed()
        composeRule.onNodeWithTag("settings_slow_captions_other_person_only").performClick()
        composeRule.onNodeWithTag("settings_caption_speed_check").performClick()
        assertEquals(listOf("OTHER_PERSON_ONLY", "check"), calls)
    }

    // #834 NPU gate: the unavailable row answers with the dialog, never turns captions on.

    @Test
    fun npuRow_tapOpensDialog_closeClosesIt_andNothingIsEnabled() {
        composeRule.setContent {
            MaterialTheme {
                CaptionsUnavailableSettings()
            }
        }

        composeRule.onNodeWithTag("settings_captions_unavailable_row").assertExists()
        composeRule.onNodeWithTag("settings_captions_unavailable_row").performClick()
        composeRule.onNodeWithTag("settings_captions_npu_dialog").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.captions_npu_body)).assertIsDisplayed()
        composeRule.onNodeWithTag("settings_captions_npu_dialog_close").performClick()
        composeRule.onAllNodesWithTag("settings_captions_npu_dialog").assertCountEquals(0)
    }

    @Test
    fun npuRow_semantics_oneNode_switchOff_withClickLabel_andEnabled() {
        composeRule.setContent {
            MaterialTheme {
                CaptionsUnavailableSettings()
            }
        }

        val row = composeRule.onNodeWithTag("settings_captions_unavailable_row")
        row.assertIsEnabled()
        row.assertHasClickAction()
        row.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        row.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        row.assert(hasClickLabel(context.getString(R.string.captions_npu_why)))
        composeRule.onNodeWithText(context.getString(R.string.captions_title)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.captions_unavailable_subtitle)).assertExists()
        composeRule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertCountEquals(1)
    }

    @Test
    fun npu_sectionWithCaptionsEnabledTrue_stillOff_andCallbackNeverCalled() {
        val calls = mutableListOf<Boolean>()
        composeRule.setContent {
            MaterialTheme {
                // As in the app: the section is taller than the screen and scrolls.
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AppearanceSettingsSection(
                        state = AppearanceSectionState(
                            themeMode = ThemeMode.SYSTEM,
                            dialpadSkin = DialpadSkin.MATERIAL_PILLS,
                            dynamicColor = false,
                            showDynamicColor = false,
                            customRingbackEnabled = false,
                            customRingbackHasPath = false,
                            customRingbackName = null,
                            autoStartSipOnBoot = false,
                            nothingGlyphEnabled = false,
                        ),
                        onSetThemeMode = {},
                        onSetDialpadSkin = {},
                        onSetDynamicColor = {},
                        onCustomRingbackToggled = {},
                        onPickRingbackClick = {},
                        onResetRingback = {},
                        onOpenAudioCodecs = {},
                        onSetAutoStartSip = {},
                        onSetGlyphEnabled = {},
                        onSetRecordingConsentEnabled = {},
                        captionsEnabled = true,
                        onSetCaptionsEnabled = { calls += it },
                        onShowFaq = {},
                        onShowPrivacyNotice = {},
                        showSipLogs = false,
                        onToggleSipLogs = {},
                        moonshineFlag = AppSeamMoonshineStub,
                        captionsSupported = { false },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("settings_captions_unavailable_row").performScrollTo().performClick()
        composeRule.onNodeWithTag("settings_captions_npu_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_captions_npu_dialog_close").performClick()
        assertEquals(emptyList<Boolean>(), calls)
        composeRule.onAllNodesWithTag("settings_captions_switch").assertCountEquals(0)
        composeRule.onAllNodesWithTag("settings_captions_engine_row").assertCountEquals(0)
        composeRule.onAllNodesWithTag("settings_captions_experimental").assertCountEquals(0)
    }

    @Test
    fun npu_sectionSupported_true_keepsTheOldBehaviour() {
        composeRule.setContent {
            MaterialTheme {
                // As in the app: the section is taller than the screen and scrolls.
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AppearanceSettingsSection(
                        state = AppearanceSectionState(
                            themeMode = ThemeMode.SYSTEM,
                            dialpadSkin = DialpadSkin.MATERIAL_PILLS,
                            dynamicColor = false,
                            showDynamicColor = false,
                            customRingbackEnabled = false,
                            customRingbackHasPath = false,
                            customRingbackName = null,
                            autoStartSipOnBoot = false,
                            nothingGlyphEnabled = false,
                        ),
                        onSetThemeMode = {},
                        onSetDialpadSkin = {},
                        onSetDynamicColor = {},
                        onCustomRingbackToggled = {},
                        onPickRingbackClick = {},
                        onResetRingback = {},
                        onOpenAudioCodecs = {},
                        onSetAutoStartSip = {},
                        onSetGlyphEnabled = {},
                        onSetRecordingConsentEnabled = {},
                        captionsEnabled = false,
                        onSetCaptionsEnabled = {},
                        onShowFaq = {},
                        onShowPrivacyNotice = {},
                        showSipLogs = false,
                        onToggleSipLogs = {},
                        moonshineFlag = AppSeamMoonshineStub,
                        captionsSupported = { true },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("settings_captions_switch").assertExists()
        composeRule.onAllNodesWithTag("settings_captions_unavailable_row").assertCountEquals(0)
        composeRule.onNodeWithTag("settings_captions_engine_row").assertExists()
    }

    private fun oldModelRows(): Int =
        composeRule.onAllNodesWithTag("settings_captions_old_model").fetchSemanticsNodes().size

    @Test
    fun npu_oldModelRow_shownWithSize_andRemovedByTap() {
        val folder = File(
            context.filesDir,
            "models/moonshine/${org.evensteven.phone.service.moonshine.MoonshineModelManifest.MODEL_DIR_NAME}",
        )
        folder.mkdirs()
        File(folder, "model.bin").writeBytes(ByteArray(1_500_000))
        try {
            composeRule.setContent {
                MaterialTheme {
                    CaptionsUnavailableSettings()
                }
            }
            composeRule.waitUntil(10_000) { oldModelRows() == 1 }
            composeRule.onNodeWithTag("settings_captions_old_model").assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.captions_old_model_title)).assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.captions_old_model_size, 1)).assertIsDisplayed()
            composeRule.onNodeWithTag("settings_captions_delete_model").performClick()
            composeRule.waitUntil(10_000) { oldModelRows() == 0 }
            assertEquals(false, File(folder, "model.bin").exists())
        } finally {
            folder.deleteRecursively()
        }
    }

    /** A model that was installed before the app started: no download ran, so only the removal itself can tell the page. */
    @Test
    fun npuModelRemoved_downloadButtonIsBackOnTheSamePage() {
        val pack = NpuModelPacks.selected()
        val dir = NpuCaptionModel.modelDir(context, pack)
        assumeFalse("a real model is installed; this test would remove it", dir.exists())
        dir.mkdirs()
        try {
            // Sparse files: the right names and sizes, no content.
            pack.files.forEach { file ->
                val target = File(dir, file.name)
                target.parentFile?.mkdirs()
                RandomAccessFile(target, "rw").use { it.setLength(file.bytes) }
            }
            File(dir, ".staged").writeText(pack.id)
            composeRule.setContent {
                MaterialTheme {
                    // As in the app: the section is taller than the screen and scrolls.
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        AppearanceSettingsSection(
                            state = AppearanceSectionState(
                                themeMode = ThemeMode.SYSTEM,
                                dialpadSkin = DialpadSkin.MATERIAL_PILLS,
                                dynamicColor = false,
                                showDynamicColor = false,
                                customRingbackEnabled = false,
                                customRingbackHasPath = false,
                                customRingbackName = null,
                                autoStartSipOnBoot = false,
                                nothingGlyphEnabled = false,
                            ),
                            onSetThemeMode = {},
                            onSetDialpadSkin = {},
                            onSetDynamicColor = {},
                            onCustomRingbackToggled = {},
                            onPickRingbackClick = {},
                            onResetRingback = {},
                            onOpenAudioCodecs = {},
                            onSetAutoStartSip = {},
                            onSetGlyphEnabled = {},
                            onSetRecordingConsentEnabled = {},
                            captionsEnabled = false,
                            onSetCaptionsEnabled = {},
                            onShowFaq = {},
                            onShowPrivacyNotice = {},
                            showSipLogs = false,
                            onToggleSipLogs = {},
                            moonshineFlag = AppSeamMoonshineStub,
                            captionsSupported = { true },
                            npuEngine = true,
                            npuBlock = { NpuCaptionSettingsSection() },
                        )
                    }
                }
            }

            waitForCount("settings_npu_block_remove", 1)
            waitForCount("settings_npu_download_model", 0)
            composeRule.onNodeWithTag("settings_npu_block_remove").performScrollTo().performClick()
            composeRule.onNodeWithTag("settings_npu_remove_confirm_remove").performClick()

            waitForCount("settings_npu_block_remove", 0)
            waitForCount("settings_npu_download_model", 1)
            composeRule.onNodeWithTag("settings_npu_download_model").performScrollTo().assertIsDisplayed()
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun waitForCount(tag: String, count: Int) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().size == count
    }
}
