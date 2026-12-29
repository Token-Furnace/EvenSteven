package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.junit.Rule
import org.junit.Test

class ScreeningPerLineSemanticsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun choiceRowsKeepTheirTextWithoutAnnouncingTheArrow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val actions = ScreeningActions()
        compose.setContent {
            MaterialTheme {
                ScreeningPerLineDialog(
                    lines = emptyList(), actions = actions, spamLists = emptyList(),
                    allowedCountries = emptySet(), isDefaultDialer = true, toneSummary = "Tone",
                    onChoose = { _, _, _ -> }, onPickTone = {}, onDismiss = {},
                )
            }
        }

        val rule = CallRule.COUNTRY
        val list = compose.onNodeWithTag("screening_per_line_list")
        list.performScrollToKey(rule.key)
        compose.onNodeWithTag("screening_rule_${rule.key}")
            .assertHasClickAction()
            .assertTextEquals(
                context.getString(R.string.screening_rule_country),
                context.getString(actions.actionFor(ScreeningActions.ALL_LINES, rule).label),
                context.getString(R.string.screening_per_line_country_note),
            )
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))

        list.performScrollToKey("tone")
        compose.onNodeWithTag("screening_tone_row")
            .assertHasClickAction()
            .assertTextEquals(context.getString(R.string.screening_tone_title), "Tone")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
    }
}
