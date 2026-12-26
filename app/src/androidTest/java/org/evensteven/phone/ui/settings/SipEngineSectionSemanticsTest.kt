package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.evensteven.phone.service.SipEngineSettingsState
import org.evensteven.phone.sip.SipEngineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Compose-semantics verification of the SIP engine CHOICE section
 * (issue #47 gap3), modeled on PushWakeChoiceSectionSemanticsTest.
 *
 * #1192: the click lives on the row via selectable(selected, Role.RadioButton)
 * and the inner RadioButton is onClick=null (visual only), so one stop per
 * choice carries name + selected state. Selection/enabled assertions target
 * that row node by role (RadioButton) plus its merged label text; the inner
 * radio's testTag nodes are merged into the row and carry no state of their
 * own.
 *
 * Row labels are the derived engine labels ("Linphone"/"Baresip"); the
 * unavailable label and active hint are the English values of
 * R.string.sip_engine_unavailable_option / R.string.sip_engine_active_hint.
 *
 * androidTest only: no Robolectric in this module. Compiled now
 * (:app:compileDebugAndroidTestKotlin), executed on an emulator when the
 * es-ship emulator door resolves (see impl report).
 */
class SipEngineSectionSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val both = listOf(SipEngineKind.LINPHONE, SipEngineKind.BARESIP)
    private val linphoneOnly = listOf(SipEngineKind.LINPHONE)

    private fun state(
        available: List<SipEngineKind> = both,
        active: SipEngineKind? = null,
        requested: SipEngineKind? = null,
        error: String? = null
    ) = SipEngineSettingsState(
        available = available,
        active = active,
        requested = requested,
        error = error
    )

    private fun setSection(
        state: SipEngineSettingsState,
        onSelect: (SipEngineKind) -> Unit = {}
    ) {
        composeRule.setContent {
            MaterialTheme {
                SipEngineSection(
                    state = state,
                    onSelect = onSelect
                )
            }
        }
    }

    /** The one accessible stop per choice: the selectable row node. */
    private fun choiceRow(label: String) = composeRule.onNode(
        hasText(label, substring = true) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    )

    // ------------------------------------------------------------------ (a)

    @Test
    fun bothKindsAvailable_showsBothRows_andBaresipClickReportsBaresipOnce() {
        val clicks = mutableListOf<SipEngineKind>()
        setSection(state(), onSelect = { clicks += it })

        composeRule.onNodeWithText("Linphone").assertIsDisplayed()
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Linphone").assertHasClickAction()
        composeRule.onNodeWithText("Baresip").assertHasClickAction()
        choiceRow("Linphone").assertIsEnabled()
        choiceRow("Baresip").assertIsEnabled()

        composeRule.onNodeWithText("Baresip").performClick()
        assertEquals(listOf(SipEngineKind.BARESIP), clicks)
    }

    // ------------------------------------------------------------------ (b)

    @Test
    fun unavailableKind_rowDisabled_showsUnavailableLabel_andClickSelectsNothing() {
        val clicks = mutableListOf<SipEngineKind>()
        setSection(state(available = linphoneOnly), onSelect = { clicks += it })

        // Baresip is not constructible in this build: its choice row is disabled,
        // the unavailable label shows, and no selection is ever reported.
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Unavailable in this build").assertIsDisplayed()
        composeRule.onNodeWithText("Linphone").assertIsDisplayed()
        choiceRow("Baresip").assertIsNotEnabled()
        choiceRow("Linphone").assertIsEnabled()
        // A disabled selectable silently drops the up-event (no click
        // action failure), so performClick is safe to call and must simply
        // never reach onSelect.
        choiceRow("Baresip").performClick()
        assertTrue(clicks.isEmpty())
    }

    // ------------------------------------------------------------------ (c)

    @Test
    fun persistedRequest_selected_andSwitchPendingShowsActiveHintNamingActiveKind() {
        var sectionState by mutableStateOf(
            state(active = SipEngineKind.LINPHONE, requested = SipEngineKind.BARESIP)
        )
        composeRule.setContent {
            MaterialTheme {
                SipEngineSection(state = sectionState, onSelect = {})
            }
        }

        // Persisted Baresip request: its choice row is the selected one.
        choiceRow("Baresip").assertIsSelected()
        choiceRow("Linphone").assertIsNotSelected()
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Linphone").assertIsDisplayed()
        // switchPending (requested != active, both non-null): the hint names
        // the running engine, Linphone.
        composeRule.onNodeWithText(
            "Active engine: Linphone. The switch applies when no call is active."
        ).assertIsDisplayed()

        // Request equals the running engine: still selected, no hint.
        composeRule.runOnIdle {
            sectionState = state(active = SipEngineKind.LINPHONE, requested = SipEngineKind.LINPHONE)
        }
        choiceRow("Linphone").assertIsSelected()
        choiceRow("Baresip").assertIsNotSelected()
        composeRule.onNodeWithText(
            "Active engine: Linphone. The switch applies when no call is active."
        ).assertDoesNotExist()
    }

    // ------------------------------------------------------------------ (d)

    @Test
    fun errorString_rendered_whenStateErrorSet() {
        setSection(state(error = "Selected SIP engine is unavailable in this build."))
        composeRule.onNodeWithText("Selected SIP engine is unavailable in this build.")
            .assertIsDisplayed()
    }

    // ------------------------------------------------------------------ (e)

    @Test
    fun freshInstall_noChoiceNoRunningEngine_defaultKindRowSelected() {
        var sectionState by mutableStateOf(state())
        val clicks = mutableListOf<SipEngineKind>()
        composeRule.setContent {
            MaterialTheme {
                SipEngineSection(state = sectionState, onSelect = { clicks += it })
            }
        }

        // Nothing persisted, nothing running yet: the bundled default kind
        // (Linphone, the registry absent default) reads as selected; the other
        // row is listed; no deferral hint, no unavailable label, no error.
        choiceRow("Linphone").assertIsSelected()
        choiceRow("Baresip").assertIsNotSelected()
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Unavailable in this build").assertDoesNotExist()
        composeRule.onNodeWithText(
            "Active engine: Linphone. The switch applies when no call is active."
        ).assertDoesNotExist()
        composeRule.onNodeWithText(
            "Active engine: Baresip. The switch applies when no call is active."
        ).assertDoesNotExist()

        // Selecting still reports through onSelect exactly once.
        composeRule.onNodeWithText("Baresip").performClick()
        assertEquals(listOf(SipEngineKind.BARESIP), clicks)
    }
}
