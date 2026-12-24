package org.evensteven.phone.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #1190: the shared search row names its field for TalkBack, empty or filled,
 * and the decorative hint behind it (plus the magnifier) is not a second stop.
 *
 * The row lives inline in EvenStevenMainScreen's topBar, so it is pinned
 * against the real MainActivity (createAndroidComposeRule, the
 * CallFailureStaysUntilClosedTest hosting) instead of a standalone host.
 * androidTest only: no Robolectric in this module; run on device/emulator.
 */
@RunWith(AndroidJUnit4::class)
class SearchRowSemanticsTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val hint: String by lazy {
        InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.search_hint)
    }

    @Test
    fun searchFieldCarriesSearchHintDescriptionAndHintTextIsNotASecondStop() {
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithContentDescription(hint).fetchSemanticsNodes().isNotEmpty()
        }

        // Empty: exactly one node (the field itself) is named by search_hint.
        composeRule.onAllNodesWithContentDescription(hint).assertCountEquals(1)
        composeRule.onNodeWithContentDescription(hint).assertExists()
        // The decorative hint behind the field must not surface as its own
        // text node (read once, on the field).
        composeRule.onAllNodes(hasText(hint)).assertCountEquals(0)
    }

    @Test
    fun searchFieldKeepsItsDescriptionOnceTyped() {
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithContentDescription(hint).fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithContentDescription(hint).performTextInput("555")
        composeRule.waitForIdle()

        // Filled: the field is still named by search_hint (the hint text is
        // gone visually, but the description must survive), exactly one stop.
        composeRule.onAllNodesWithContentDescription(hint).assertCountEquals(1)
        composeRule.onNodeWithContentDescription(hint).assertTextContains("555")
        composeRule.onAllNodes(hasText(hint)).assertCountEquals(0)
    }
}
