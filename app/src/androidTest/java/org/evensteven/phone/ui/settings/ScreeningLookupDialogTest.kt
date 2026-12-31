package org.evensteven.phone.ui.settings

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.ScreeningActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The real dialogs with local callbacks only. No account, call or network access. */
class ScreeningLookupDialogTest {
    @get:Rule val rule = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var confirmed = 0
    private var dismissed = 0

    private fun question(severalLines: Boolean) {
        rule.setContent {
            MaterialTheme {
                ScreeningLookupConsentDialog(severalLines, { confirmed++ }, { dismissed++ })
            }
        }
    }

    private fun screenshot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("lookupScreenshots") != "true") return
        rule.waitForIdle()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(context.getExternalFilesDir(null), "$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun twoLinesDiscloseAllFieldsBeforeConfirmation() {
        question(severalLines = true)
        rule.onNodeWithText(context.getString(R.string.screening_lookup_consent_title)).assertIsDisplayed()
        screenshot("lookup-top")
        for (id in listOf(
            R.string.screening_lookup_consent_when,
            R.string.screening_lookup_consent_ip,
            R.string.screening_lookup_consent_time,
            R.string.screening_lookup_consent_app,
            R.string.screening_lookup_consent_retention,
            R.string.screening_lookup_consent_lines,
            R.string.screening_lookup_consent_warns,
        )) {
            rule.onNodeWithText(context.getString(id)).performScrollTo().assertIsDisplayed()
            if (id == R.string.screening_lookup_consent_retention) screenshot("lookup-retention")
        }
        screenshot("lookup-bottom")
        assertEquals(0, confirmed)
        rule.onNodeWithTag("screening_lookup_confirm").assertIsDisplayed().performClick()
        assertEquals(1, confirmed)
        assertEquals(0, dismissed)
    }

    @Test
    fun oneLineOmitsLineChoicesAndCancelDoesNotEnableLookup() {
        question(severalLines = false)
        rule.onNodeWithText(context.getString(R.string.screening_lookup_consent_lines)).assertDoesNotExist()
        rule.onNodeWithTag("screening_lookup_cancel").assertIsDisplayed().performClick()
        assertEquals(1, dismissed)
        assertEquals(0, confirmed)
    }

    @Test
    fun leaveOneOfTwoLinesOut() {
        var changed: Pair<String, CallAction?>? = null
        rule.setContent {
            MaterialTheme {
                ScreeningPerLineDialog(
                    lines = listOf(ScreeningLine("sim:1", "SIM 1"), ScreeningLine("sip:a", "Internet")),
                    actions = ScreeningActions().withLookup(true),
                    spamLists = emptyList(),
                    allowedCountries = emptySet(),
                    isDefaultDialer = true,
                    toneSummary = "",
                    onChoose = { line, rule, action ->
                        assertEquals(LOOKUP_RULE, rule)
                        changed = line to action
                    },
                    onPickTone = {},
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("screening_line_sip:a").performClick()
        val row = "screening_rule_${LOOKUP_RULE.key}"
        rule.onNodeWithTag("screening_per_line_list").performScrollToNode(hasTestTag(row))
        rule.onNodeWithTag(row).assertIsDisplayed()
        screenshot("lookup-line")
        rule.onNodeWithTag(row).performClick()
        rule.onNodeWithTag("screening_action_same").assertIsDisplayed()
            .assertTextEquals(context.getString(R.string.screening_lookup_action_warn))
        screenshot("lookup-choices")
        rule.onNodeWithText(context.getString(R.string.screening_lookup_action_off)).performClick()
        assertEquals("sip:a" to CallAction.OFF, changed)
    }
}
