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
import org.junit.Assert.assertTrue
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
    fun unheldRoleStillRequiresAgreeAndNotNowRemainsAvailable() {
        composeRule.setContent {
            MaterialTheme { shown.value?.let { RoleConsentDialog(it, gate::agree, gate::notNow) } }
        }
        composeRule.runOnIdle { gate.request(RoleConsent.TEXTS) }
        composeRule.onNodeWithText(text(R.string.role_consent_texts_title)).assertIsDisplayed()
        composeRule.onNodeWithTag("role_consent_not_now").assertIsDisplayed()
        composeRule.onNodeWithTag("role_consent_agree").performClick()
        composeRule.runOnIdle { assertEquals(listOf(RoleConsent.TEXTS), launched) }
    }

    @Test
    fun bothHeldRolesShowOneCombinedInformationPopupAndCloseDoesNotRequestAnything() {
        var closed = false
        composeRule.setContent {
            MaterialTheme {
                HeldRoleInfoDialog(setOf(RoleConsent.CALLS, RoleConsent.TEXTS)) { closed = true }
            }
        }
        composeRule.onNodeWithText(text(R.string.role_held_both_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.role_held_both_body)).assertIsDisplayed()
        composeRule.onNodeWithTag("role_held_close").assertIsDisplayed()
        composeRule.onNodeWithTag("role_consent_agree").assertDoesNotExist()
        composeRule.onNodeWithTag("role_consent_not_now").assertDoesNotExist()
        composeRule.onNodeWithTag("role_held_close").performClick()
        composeRule.runOnIdle {
            assertTrue(closed)
            assertEquals(emptyList<RoleConsent>(), launched)
        }
    }
}
