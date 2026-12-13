package org.evensteven.phone.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.junit.Rule
import org.junit.Test

/** Compose semantics checks for line selection: action names, state, active line. */
class LinePickerDialogA11yTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val sim = SimLineDescriptor(CallLineId.Sim("com.android.phone", "1"), 0, "Test SIM", phoneNumber = "555")
    private val sip = SipLineDescriptor("acct-1", "Lab SIP", "user", "127.0.0.1", true, RegistrationState.REGISTERED)

    private fun show(selected: CallLineId? = null) {
        compose.setContent {
            LinePickerDialog(
                targetDisplay = "123",
                lines = AvailableLinesSnapshot(listOf(sim), listOf(sip)),
                selectedLineId = selected,
                onSelectLine = {},
                onDismiss = {}
            )
        }
    }

    @Test
    fun rows_are_buttons() {
        show()
        compose.onNodeWithText("Test SIM").assertHasClickAction()
        compose.onNodeWithText("Lab SIP").assertHasClickAction()
    }

    @Test
    fun sip_row_reports_registration_state() {
        show()
        val label = compose.activity.getString(RegistrationState.REGISTERED.labelRes)
        compose.onNodeWithText("Lab SIP").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)
        )
    }

    @Test
    fun active_line_is_reported_selected() {
        show(selected = sip.id)
        compose.onNodeWithText("Lab SIP").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)
        )
    }
}
