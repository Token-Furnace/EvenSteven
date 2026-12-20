package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.evensteven.phone.service.SipEngineSettingsState
import org.evensteven.phone.sip.SipEngineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * INDEPENDENT compose-semantics verification of the SIP engine CHOICE section
 * (issue #47 gap3), modeled on PushWakeChoiceSectionSemanticsTest.
 *
 * Row labels are the derived engine labels ("Linphone"/"Baresip", from
 * sipEngineLabel); the unavailable label and the active hint are the English
 * values of R.string.sip_engine_unavailable_option ("Unavailable in this
 * build") and R.string.sip_engine_active_hint ("Active engine: %1$s. The
 * switch applies when no call is active."). Replace the literals with
 * composeRule.activity.getString(R.string.x) if they are renamed.
 *
 * androidTest only: the project has no Robolectric and ui-test-junit4 is an
 * androidTest dependency, so this cannot run as a host test. It is written to
 * be COMPILED now (:app:compileDebugAndroidTestKotlin) and executed on an
 * emulator when one is claimed.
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

    // ------------------------------------------------------------------ (a)

    @Test
    fun bothKindsAvailable_showsBothRows_andBaresipClickReportsBaresipOnce() {
        var clicked: SipEngineKind? = null
        var clicks = 0
        setSection(state(), onSelect = { kind ->
            clicked = kind
            clicks++
        })

        composeRule.onNodeWithText("Linphone").assertIsDisplayed()
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Linphone").assertHasClickAction()
        composeRule.onNodeWithText("Baresip").assertHasClickAction()

        composeRule.onNodeWithText("Baresip").performClick()
        assertEquals(SipEngineKind.BARESIP, clicked)
        assertEquals(1, clicks)
    }

    // ------------------------------------------------------------------ (b)

    @Test
    fun unavailableKind_rowDisabled_showsUnavailableLabel_andClickSelectsNothing() {
        var clicked: SipEngineKind? = null
        setSection(state(available = linphoneOnly), onSelect = { clicked = it })

        // Baresip is not constructible in this build: its row still exists,
        // carries the unavailable label and never reports a selection.
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Unavailable in this build").assertIsDisplayed()
        composeRule.onNodeWithText("Linphone").assertIsDisplayed()
        try {
            composeRule.onNodeWithText("Baresip").performClick()
        } catch (ignored: AssertionError) {
            // A disabled row may expose no click action at all; either way the
            // selection callback must stay untouched.
        }
        assertNull(clicked)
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

        // Persisted Baresip request: its row is the selected one.
        composeRule.onNodeWithText("Baresip").assertIsSelected()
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
        composeRule.onNodeWithText("Linphone").assertIsSelected()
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
        var clicked: SipEngineKind? = null
        composeRule.setContent {
            MaterialTheme {
                SipEngineSection(state = sectionState, onSelect = { clicked = it })
            }
        }

        // Nothing persisted, nothing running yet: the bundled default kind
        // (Linphone, the registry absent default) reads as selected; the other
        // row is listed; no deferral hint, no unavailable label, no error.
        composeRule.onNodeWithText("Linphone").assertIsSelected()
        composeRule.onNodeWithText("Baresip").assertIsDisplayed()
        composeRule.onNodeWithText("Unavailable in this build").assertDoesNotExist()
        composeRule.onNodeWithText(
            "Active engine: Linphone. The switch applies when no call is active."
        ).assertDoesNotExist()
        composeRule.onNodeWithText(
            "Active engine: Baresip. The switch applies when no call is active."
        ).assertDoesNotExist()

        // Selecting still reports through onSelect.
        composeRule.onNodeWithText("Linphone").performClick()
        assertEquals(SipEngineKind.LINPHONE, clicked)
    }
}
