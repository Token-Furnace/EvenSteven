package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.ListTapBehavior
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * #1192 semantics of the routing radio CHOICE rows (tap behavior, dialpad
 * call-button mode): one selectable row stop per choice with name + selected
 * state; the inner RadioButton is onClick=null visual only.
 *
 * androidTest only: compiled now (:app:compileDebugAndroidTestKotlin),
 * executed on an emulator when the es-ship emulator door resolves.
 */
class SettingsRoutingChoicesSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun choiceRow(label: String) = composeRule.onNode(
        hasText(label, substring = true) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    )

    private fun section(
        tap: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
        dialpad: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
        onTap: (ListTapBehavior) -> Unit = {},
        onDialpad: (DialpadCallButtonMode) -> Unit = {}
    ) {
        composeRule.setContent {
            MaterialTheme {
                RoutingSettingsSection(
                    state = RoutingSectionState(
                        forceEmergencyViaSim = false,
                        listTapBehavior = tap,
                        dialpadCallButtonMode = dialpad,
                        openDialpadOnStart = false
                    ),
                    onForceEmergencyToggled = {},
                    onSetListTapBehavior = onTap,
                    onSetDialpadCallButtonMode = onDialpad,
                    onSetOpenDialpadOnStart = {},
                    onEmergencyAdvancedClick = {}
                )
            }
        }
    }

    @Test
    fun tapChoiceRows_areNamedRadioStops_selectedOnCurrent_andClickReportsOnce() {
        val taps = mutableListOf<ListTapBehavior>()
        section(onTap = { taps += it })

        choiceRow("Smart (Recents").assertIsSelected()
        choiceRow("Always use currently selected line").assertIsNotSelected()
        choiceRow("Always ask which line to use").assertIsNotSelected()
        choiceRow("Always ask which line to use").assertHasClickAction()
        choiceRow("Always ask which line to use").assertIsEnabled()

        choiceRow("Always ask which line to use").performClick()
        assertEquals(listOf(ListTapBehavior.ALWAYS_ASK), taps)
    }

    @Test
    fun dialpadChoiceRows_areNamedRadioStops_selectedOnCurrent_andClickReportsOnce() {
        val modes = mutableListOf<DialpadCallButtonMode>()
        section(onDialpad = { modes += it })

        choiceRow("Single button").assertIsSelected()
        choiceRow("Two buttons").assertIsNotSelected()
        choiceRow("Two buttons").assertHasClickAction()
        choiceRow("Two buttons").assertIsEnabled()

        choiceRow("Two buttons").performClick()
        assertEquals(listOf(DialpadCallButtonMode.SIM_AND_SIP), modes)
    }
}
