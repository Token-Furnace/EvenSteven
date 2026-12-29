package org.evensteven.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.data.RoleConsent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class RoleConsentDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val shown = mutableStateOf<RoleConsent?>(null)
    private val launched = mutableListOf<RoleConsent>()
    private val gate = RoleConsentGate(shown, save = { _, _ -> }) { launched += it }

    private fun text(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test
    fun eachRoleShowsItsOwnWordsAndOnlyAgreeRequestsIt() {
        composeRule.setContent {
            MaterialTheme {
                shown.value?.let { RoleConsentDialog(it, gate::agree, gate::notNow) }
            }
        }
        mapOf(
            RoleConsent.CALLS to (R.string.role_consent_calls_title to R.string.role_consent_calls_body),
            RoleConsent.TEXTS to (R.string.role_consent_texts_title to R.string.role_consent_texts_body),
        ).forEach { (consent, words) ->
            composeRule.runOnIdle { gate.request(consent) }
            composeRule.onNodeWithText(text(words.first)).assertIsDisplayed()
            composeRule.onNodeWithText(text(words.second)).assertIsDisplayed()
            composeRule.onNodeWithTag("role_consent_not_now").performClick()
            composeRule.onNodeWithText(text(words.first)).assertDoesNotExist()
        }
        composeRule.runOnIdle {
            assertEquals(emptyList<RoleConsent>(), launched)
            gate.request(RoleConsent.TEXTS)
        }
        composeRule.onNodeWithTag("role_consent_agree").performClick()
        composeRule.runOnIdle { assertEquals(listOf(RoleConsent.TEXTS), launched) }
    }
}
