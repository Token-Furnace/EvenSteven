package org.evensteven.phone.ui.incall

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NoCaptionsReason
import org.junit.Rule
import org.junit.Test

/**
 * #834 (DESIGN-C 2.7): Compose-semantics proof of the in-call captions region
 * - rendering states, the exact paused string, and the keyguard mask hiding
 * every caption text node. The keyguard state is pinned through the
 * [InCallCaptions] test seam because an instrumented test cannot lock the
 * device; the real KeyguardManager observation is exercised by the host
 * reducer test and manual acceptance.
 *
 * androidTest only (no Robolectric in this module). Written and compiled now;
 * executed on a booked emulator when one is cheaply available - not run in
 * this slice (no emulator booking held).
 */
class InCallCaptionsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun snapshot(
        state: CaptionsState = CaptionsState.LIVE,
        segments: List<CaptionSegment> = emptyList(),
        partials: Map<CaptionDirection, org.evensteven.phone.model.CaptionPartial> = emptyMap(),
    ) = LiveCaptions(callKey = "call-1", state = state, segments = segments, partials = partials)

    private fun final(seq: Long, direction: CaptionDirection, text: String) =
        CaptionSegment(seq = seq, direction = direction, kind = CaptionKind.FINAL, text = text, tMs = seq)

    private fun gap(seq: Long, direction: CaptionDirection) =
        CaptionSegment(seq = seq, direction = direction, kind = CaptionKind.GAP, text = "", tMs = seq, endMs = seq + 100)

    private fun setContent(captions: LiveCaptions?, locked: Boolean? = null, noCaptions: NoCaptionsReason? = null) {
        composeRule.setContent {
            MaterialTheme {
                InCallCaptions(captions = captions, lockedOverride = locked, noCaptions = noCaptions)
            }
        }
    }

    @Test
    fun off_composesNothing() {
        setContent(captions = null)
        composeRule.onAllNodesWithTag("incall_captions_region").assertCountEquals(0)
    }

    @Test
    fun live_showsSpeakerLabelsFinalsAndGapToken() {
        setContent(
            captions = snapshot(
                segments = listOf(
                    final(0, CaptionDirection.NEAR, "hello from one"),
                    gap(1, CaptionDirection.FAR),
                    final(2, CaptionDirection.FAR, "reply from two"),
                ),
            ),
        )
        composeRule.onNodeWithTag("incall_captions_region").assertIsDisplayed()
        composeRule.onNodeWithText("Speaker 1: hello from one").assertIsDisplayed()
        composeRule.onNodeWithText("Speaker 2: reply from two").assertIsDisplayed()
        composeRule.onNodeWithText("[gap]").assertIsDisplayed()
    }

    @Test
    fun paused_showsExactMessage_andKeepsFinals() {
        setContent(
            captions = snapshot(
                state = CaptionsState.PAUSED_CANT_KEEP_UP,
                segments = listOf(final(0, CaptionDirection.NEAR, "kept final")),
            ),
        )
        composeRule.onNodeWithTag("incall_captions_paused").assertIsDisplayed()
        composeRule.onNodeWithText("Live captions paused: this phone can't keep up").assertIsDisplayed()
        composeRule.onNodeWithText("Speaker 1: kept final").assertIsDisplayed()
    }

    @Test
    fun onePausedSide_isNamed() {
        setContent(captions = snapshot(state = CaptionsState.LIVE).copy(pausedSides = setOf(CaptionDirection.NEAR)))
        composeRule.onNodeWithTag("incall_captions_paused_side").assertIsDisplayed()
        composeRule.onNodeWithText("Speaker 1: Live captions paused: this phone can't keep up").assertIsDisplayed()
        composeRule.onNodeWithTag("incall_captions_paused").assertDoesNotExist()
    }

    @Test
    fun locked_hidesEveryCaptionTextNode() {
        setContent(
            captions = snapshot(
                segments = listOf(final(0, CaptionDirection.NEAR, "secret words")),
            ),
            locked = true,
        )
        composeRule.onNodeWithTag("incall_captions_locked").assertIsDisplayed()
        composeRule.onNodeWithText("Captions hidden while locked").assertIsDisplayed()
        // Privacy: neither the caption text nor the speaker label is in the tree.
        composeRule.onNodeWithText("secret words").assertDoesNotExist()
        composeRule.onNodeWithText("Speaker 1: secret words").assertDoesNotExist()
        composeRule.onNodeWithTag("incall_captions_list").assertDoesNotExist()
    }

    @Test
    fun unlocked_revealsTheSameCoordinatorContent() {
        setContent(
            captions = snapshot(segments = listOf(final(0, CaptionDirection.FAR, "visible now"))),
            locked = false,
        )
        composeRule.onNodeWithText("Speaker 2: visible now").assertIsDisplayed()
        composeRule.onNodeWithTag("incall_captions_locked").assertDoesNotExist()
    }

    @Test
    fun secondCall_saysThatTheHeldCallUsesTheCaptions() {
        setContent(captions = null, locked = false, noCaptions = NoCaptionsReason.USED_BY_HELD_CALL)
        composeRule.onNodeWithText("No captions on this call: the call on hold is using them.").assertIsDisplayed()
    }

    @Test
    fun secondCall_afterTheHeldCallEnded_saysNoCaptions() {
        setContent(captions = null, locked = false, noCaptions = NoCaptionsReason.NONE_THIS_CALL)
        composeRule.onNodeWithText("No captions on this call.").assertIsDisplayed()
    }

    @Test
    fun secondCall_lockedPhone_hidesTheReason() {
        setContent(captions = null, locked = true, noCaptions = NoCaptionsReason.USED_BY_HELD_CALL)
        composeRule.onNodeWithTag("incall_captions_locked").assertIsDisplayed()
        composeRule.onNodeWithTag("incall_captions_unavailable").assertDoesNotExist()
    }
}
