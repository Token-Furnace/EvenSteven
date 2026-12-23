package org.evensteven.phone.ui.incall

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.SideCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** #834: the slow-phone question and the quiet status lines of the live view. */
class InCallSlowPhonePromptTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun card(calls: MutableList<String>) = composeRule.setContent {
        MaterialTheme {
            SlowPhoneCaptionsCard(onChoose = { calls += it.name }, onDismiss = { calls += "dismiss" })
        }
    }

    private fun tap(vararg tags: String) = tags.forEach {
        composeRule.onNodeWithTag("slow_walk_$it").performScrollTo().performClick()
    }

    private fun shows(id: Int) = composeRule
        .onNodeWithText(context.getString(id), substring = true)
        .performScrollTo().assertIsDisplayed()

    @Test
    fun recordingTheOtherPerson_isExplained_andStoredOnlyByTheLastTap() {
        val calls = mutableListOf<String>()
        card(calls)

        shows(R.string.slow_captions_both_body)
        tap("both")
        shows(R.string.slow_captions_me_records)
        shows(R.string.slow_captions_storage)
        tap("me_live")
        shows(R.string.slow_captions_record_law)
        assertEquals("nothing is chosen yet", emptyList<String>(), calls)
        tap("record_other")
        assertEquals(listOf(SlowPhoneCaptions.THEIR_SIDE_LATER.name), calls)
    }

    @Test
    fun back_andNotNow_storeNothing() {
        val calls = mutableListOf<String>()
        card(calls)

        tap("both", "me_live", "back", "back", "one", "back", "dismiss")
        assertEquals(listOf("dismiss"), calls)
    }

    @Test
    fun oneSideOnly_recordsNothing() {
        val calls = mutableListOf<String>()
        card(calls)

        tap("one")
        shows(R.string.slow_captions_me_only)
        tap("me_live")
        assertEquals(listOf(SlowPhoneCaptions.MY_SIDE_ONLY.name), calls)
    }

    private fun live(
        near: SideCaptions,
        state: CaptionsState = CaptionsState.LIVE,
        far: SideCaptions = SideCaptions.LIVE,
    ) = composeRule.setContent {
        MaterialTheme {
            InCallCaptions(
                captions = LiveCaptions("call", state, emptyList(), emptyMap()),
                lockedOverride = false,
                near = near,
                far = far,
            )
        }
    }

    private fun status(vararg ids: Int) = composeRule.onNodeWithTag("incall_captions_near_status")
        .assertTextEquals(ids.joinToString("\n") { context.getString(it) })

    @Test
    fun live_onlyOtherSide_isSaid() {
        live(SideCaptions.NONE)
        status(R.string.captions_only_other)
        composeRule.onNodeWithTag("incall_captions_experimental").assertIsDisplayed()
    }

    @Test
    fun live_ownSideLater_isSaid() {
        live(SideCaptions.SAVE_FOR_LATER)
        status(R.string.captions_live_other, R.string.captions_recording_mine)
    }

    @Test
    fun live_otherPersonRecorded_isSaid() {
        live(SideCaptions.LIVE, far = SideCaptions.SAVE_FOR_LATER)
        status(R.string.captions_live_mine, R.string.captions_recording_theirs)
    }

    @Test
    fun paused_saysThatCaptionsRestart() {
        live(SideCaptions.LIVE, CaptionsState.PAUSED_CANT_KEEP_UP)
        composeRule.onNodeWithText(context.getString(R.string.captions_restart)).assertIsDisplayed()
    }

    /** Without an engine nothing is captioned, so only that is said (#833 needs the height). */
    @Test
    fun noEngine_doesNotSpeakOfMissedWords() {
        live(SideCaptions.LIVE, CaptionsState.UNAVAILABLE)
        composeRule.onNodeWithTag("incall_captions_unavailable").assertIsDisplayed()
        composeRule.onNodeWithTag("incall_captions_experimental").assertDoesNotExist()
    }
}
