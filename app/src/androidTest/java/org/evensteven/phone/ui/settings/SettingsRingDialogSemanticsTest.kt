package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingTone
import org.junit.Rule
import org.junit.Test

/**
 * #1192 semantics of the ring editor's tone CHOICE rows: one selectable row
 * stop per choice with name + selected state; the inner RadioButton is
 * onClick=null visual only. The custom-file radio is standalone (no clickable
 * row) and stays untouched.
 *
 * androidTest only: compiled now (:app:compileDebugAndroidTestKotlin),
 * executed on an emulator when the es-ship emulator door resolves.
 */
class SettingsRingDialogSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun dialog(initial: AccountRingSettings = AccountRingSettings.DEFAULT) {
        composeRule.setContent {
            MaterialTheme {
                RingSettingsDialog(
                    accountLabel = "Test account",
                    initial = initial,
                    onPickCustomTone = { Result.success("/tmp/ring-test") },
                    onSave = {},
                    onDismiss = {}
                )
            }
        }
    }

    private fun toneRow(label: String) = composeRule.onNode(
        hasText(label, substring = true) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    )

    @Test
    fun systemDefaultRow_isNamedRadioStop_selectedByDefault_andClickable() {
        dialog()

        toneRow("System default").assertIsSelected()
        toneRow("System default").assertHasClickAction()
        toneRow("System default").assertIsEnabled()
    }

    @Test
    fun systemDefaultRowClick_selectsSystemDefaultTone() {
        dialog(initial = AccountRingSettings(tone = RingTone.Preinstalled("content://x")))

        toneRow("System default").assertIsNotSelected()
        toneRow("System default").performClick()
        toneRow("System default").assertIsSelected()
    }

    @Test
    fun silentMode_disablesTheToneRows() {
        dialog(initial = AccountRingSettings.DEFAULT.copy(silent = true))

        toneRow("System default").assertIsNotEnabled()
    }

    @Test
    fun customStandaloneRadio_keepsItsNamedStop() {
        dialog()

        composeRule.onNodeWithTag("ring_tone_custom").assertExists()
        composeRule.onNodeWithContentDescription("Custom audio file").assertExists()
        composeRule.onNodeWithContentDescription("Custom audio file").assertHasClickAction()
    }
}
