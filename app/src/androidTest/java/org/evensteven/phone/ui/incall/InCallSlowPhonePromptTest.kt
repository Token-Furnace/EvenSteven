package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** #834: the slow-phone question and the quiet status lines of the live view. */
class InCallSlowPhonePromptTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun card_saysItRecords_andEachButtonReportsItsChoice() {
        val calls = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SlowPhoneCaptionsCard(onChoose = { calls += it.name }, onDismiss = { calls += "dismiss" })
                }
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.slow_captions_later_body), substring = true)
            .performScrollTo().assertIsDisplayed()
        assertEquals("nothing is chosen for the user", emptyList<String>(), calls)
        listOf("later", "other", "off", "dismiss").forEach {
            composeRule.onNodeWithTag("incall_slow_captions_$it").performScrollTo().performClick()
        }
        assertEquals(
            listOf(
                SlowPhoneCaptions.MY_SIDE_LATER.name,
                SlowPhoneCaptions.OTHER_PERSON_ONLY.name,
                SlowPhoneCaptions.OFF.name,
                "dismiss",
            ),
            calls,
        )
    }

    private fun live(near: NearCaptions, state: CaptionsState = CaptionsState.LIVE) = composeRule.setContent {
        MaterialTheme {
            InCallCaptions(
                captions = LiveCaptions("call", state, emptyList(), emptyMap()),
                lockedOverride = false,
                near = near,
            )
        }
    }

    @Test
    fun live_onlyOtherSide_isSaid() {
        live(NearCaptions.NONE)
        composeRule.onNodeWithText(context.getString(R.string.captions_only_other)).assertIsDisplayed()
        composeRule.onNodeWithTag("incall_captions_experimental").assertIsDisplayed()
    }

    @Test
    fun live_ownSideLater_isSaid() {
        live(NearCaptions.SAVE_FOR_LATER)
        composeRule.onNodeWithText(context.getString(R.string.captions_near_later)).assertIsDisplayed()
    }

    @Test
    fun paused_saysThatCaptionsRestart() {
        live(NearCaptions.LIVE, CaptionsState.PAUSED_CANT_KEEP_UP)
        composeRule.onNodeWithText(context.getString(R.string.captions_restart)).assertIsDisplayed()
    }

    /** Without an engine nothing is captioned, so only that is said (#833 needs the height). */
    @Test
    fun noEngine_doesNotSpeakOfMissedWords() {
        live(NearCaptions.LIVE, CaptionsState.UNAVAILABLE)
        composeRule.onNodeWithTag("incall_captions_unavailable").assertIsDisplayed()
        composeRule.onNodeWithTag("incall_captions_experimental").assertDoesNotExist()
    }
}
