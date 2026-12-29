package org.evensteven.phone.voicemail

import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoicemailRetryTest {
    private val rig = VoicemailRig()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(rig).around(compose)
    private val requests = mutableListOf<Int>()
    private val cached = SavedVoicemail(42L, null, 1L, 3, false, false, "cached.amr", ownKey = "saved 42")

    private fun open() {
        rig.voicemail.store.update {
            it.copy(
                phase = VoicemailPhase.READY,
                subscriptionId = 7,
                problem = VoicemailProblem.LOGIN_REFUSED,
                messages = listOf(cached),
            )
        }
        compose.setContent {
            val player = remember { VoicemailPlayer(rig.context) }
            VoicemailScreen(rig.voicemail, Modifier, player = player, retrySetup = { reviewed ->
                requests.add(reviewed.subscriptionId)
                rig.voicemail.store.update {
                    it.copy(phase = VoicemailPhase.WAITING_FOR_CARRIER, problem = null, requestedAtMs = 1L)
                }
                null
            })
        }
        compose.waitForIdle()
    }

    @Test
    fun reviewAndCancelSendNothingAndConfirmationKeepsTheRow() {
        open()
        assertEquals(emptyList<Int>(), requests)
        compose.onNodeWithTag("vvm_set_up_again").performClick()
        compose.onNodeWithTag("vvm_retry_notice").assertIsDisplayed()
        compose.onNodeWithTag("vvm_retry_cancel").performClick()
        compose.onNodeWithTag("vvm_retry_notice").assertDoesNotExist()
        assertEquals(emptyList<Int>(), requests)
        assertEquals(listOf(cached), rig.state.messages)

        compose.onNodeWithTag("vvm_set_up_again").performClick()
        compose.onNodeWithTag("vvm_retry_confirm").performClick()
        compose.onNodeWithTag("vvm_message").performScrollTo().assertIsDisplayed()
        assertEquals(listOf(7), requests)
        compose.onNodeWithTag("vvm_send_again").performScrollTo().performClick()
        compose.onNodeWithTag("vvm_retry_notice").assertIsDisplayed()
        assertEquals(listOf(7), requests)
        assertEquals(listOf(cached), rig.state.messages)
        assertEquals(0, rig.server.connections.get())
    }

    @Test
    fun aRecoveredMailboxDismissesTheReviewWithoutSending() {
        open()
        compose.onNodeWithTag("vvm_set_up_again").performClick()
        compose.onNodeWithTag("vvm_retry_confirm").assertIsDisplayed()
        rig.voicemail.store.update { it.copy(problem = null) }
        compose.onNodeWithTag("vvm_retry_confirm").assertDoesNotExist()
        compose.onNodeWithTag("vvm_set_up_again").assertDoesNotExist()
        assertEquals(emptyList<Int>(), requests)
    }
}
