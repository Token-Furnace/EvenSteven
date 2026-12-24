package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.evensteven.phone.model.CallLineId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * #1192 semantics of the emergency routing advanced dialog's line picker rows:
 * one selectable row stop per choice with name + selected state; the inner
 * RadioButton is onClick=null visual only. The picked-removed standalone
 * radio (no clickable row) is audited-clean and stays untouched.
 *
 * androidTest only: compiled now (:app:compileDebugAndroidTestKotlin),
 * executed on an emulator when the es-ship emulator door resolves.
 */
class SettingsEmergencyDialogSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun dialog(
        noSimLine: CallLineId? = null,
        lineFailLine: CallLineId? = null,
        onNoSim: (CallLineId?) -> Unit = {},
        onFail: (CallLineId?) -> Unit = {}
    ) {
        composeRule.setContent {
            MaterialTheme {
                EmergencyRoutingAdvancedDialog(
                    sims = emptyList(),
                    sipAccounts = emptyList(),
                    noSimLine = noSimLine,
                    lineFailLine = lineFailLine,
                    allowUnencrypted = false,
                    allowPathSkip = false,
                    onSetNoSimLine = onNoSim,
                    onSetLineFailLine = onFail,
                    onSetAllowUnencrypted = {},
                    onSetAllowPathSkip = {},
                    onDismiss = {}
                )
            }
        }
    }

    @Test
    fun noneRows_areSingleRadioStops_selected_andClickReports() {
        val noSim = mutableListOf<CallLineId?>()
        val fail = mutableListOf<CallLineId?>()
        dialog(onNoSim = { noSim += it }, onFail = { fail += it })

        val noSimRow = composeRule.onNodeWithTag("emergency_no_sim_option")
        noSimRow.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        noSimRow.assertIsSelected()
        noSimRow.assertHasClickAction()
        noSimRow.assertIsEnabled()
        noSimRow.performClick()
        assertEquals(listOf<CallLineId?>(null), noSim)

        val failRow = composeRule.onNodeWithTag("emergency_line_fail_option")
        failRow.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        failRow.assertIsSelected()
        failRow.assertHasClickAction()
        failRow.performClick()
        assertEquals(listOf<CallLineId?>(null), fail)
    }

    @Test
    fun pickedRemovedRow_keepsStandaloneRemovedRadio_andLabel() {
        dialog(noSimLine = CallLineId.Sip("gone"))

        composeRule.onNodeWithTag("emergency_line_option_removed").assertExists()
        composeRule.onNodeWithText("Previously picked line", substring = true).assertIsDisplayed()
    }
}
