package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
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
 * onClick=null visual only. The custom-file row is the same selectable-row
 * stop (#1192 residual), and the silent/vibrate/vibrate-only switch rows are
 * one toggleable row stop each; the inner Switch/RadioButton is visual only.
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

    private fun switchRow(label: String) = composeRule.onNode(
        hasText(label, substring = true) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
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
    fun customRow_isOneSelectableRadioStop_namedByMergedText() {
        dialog()

        // #1192 residual: the row itself is the stop now; its merged text names
        // it ("Custom audio file" + file label), Role.RadioButton, selected state
        // from the row selectable, click action from the row.
        val row = composeRule.onNode(
            hasText("Custom audio file", substring = true) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        )
        row.assertExists()
        row.assertIsNotSelected()
        row.assertIsEnabled()
        row.assertHasClickAction()
        // The inner visual RadioButton keeps its tag (unmerged tree); the merged
        // row stop carries no content description of its own anymore.
        composeRule.onNodeWithTag("ring_tone_custom", true).assertExists()
        composeRule.onNodeWithContentDescription("Custom audio file").assertDoesNotExist()
    }

    @Test
    fun silentRow_isOneSwitchStop_andTogglesThroughTheRow() {
        dialog()

        val row = switchRow("Silent")
        row.assertIsOff()
        row.assertIsEnabled()
        row.assertHasClickAction()
        row.performClick()
        row.assertIsOn()
    }

    @Test
    fun vibrateRow_isOneSwitchStop_disabledWhileVibrateOnly_andTogglesThroughTheRow() {
        dialog()

        val row = switchRow("Vibrate")
        row.assertIsOff()
        row.assertIsEnabled()
        row.assertHasClickAction()
        row.performClick()
        row.assertIsOn()
    }

    @Test
    fun vibrateRowWhileVibrateOnly_showsOnButIsDisabled() {
        dialog(initial = AccountRingSettings.DEFAULT.copy(vibrateOnly = true))

        val row = switchRow("Vibrate")
        row.assertIsOn()
        row.assertIsNotEnabled()
    }

    @Test
    fun vibrateOnlyRow_isOneSwitchStop_andTogglesThroughTheRow() {
        dialog()

        val row = switchRow("Vibrate only")
        row.assertIsOff()
        row.assertIsEnabled()
        row.assertHasClickAction()
        row.performClick()
        row.assertIsOn()
    }

    @Test
    fun switchRows_areOneStopEach() {
        dialog()

        composeRule.onAllNodes(
            hasText("Silent", substring = true) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ).assertCountEquals(1)
        composeRule.onAllNodes(
            hasText("Vibrate only", substring = true) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ).assertCountEquals(1)
    }
}
