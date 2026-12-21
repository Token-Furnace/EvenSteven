package org.evensteven.phone.ui.dialpad

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.model.DialpadSkin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Issue #524 regression: the SIP Audio/Video call buttons must expose the
 * plain-text content descriptions "Call via SIP: Audio" / "Call via SIP:
 * Video" (no U+2066..U+2069 bidi isolates), so plain-text semantics
 * matching finds them, and clicking each fires the matching callback.
 *
 * Modelled on SemanticsRegressionTest: createComposeRule + a minimal
 * MaterialTheme host, no MainActivity, no permission or real call.
 * Assumes the test device/emulator locale is English (values/strings.xml:
 * call_via_sip="Call via SIP", audio="Audio", video="Video").
 */
class DialpadCallButtonsSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun dualCallButtonsExposePlainSipAudioAndVideoDescriptionsAndFireCallbacks() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                DialpadDualCallButtons(
                    state = DualCallButtonState(canCallSim = true, canCallSip = true),
                    simButtonLabel = DialpadSimButtonLabel.GenericCallViaSim,
                    onSimClick = { events += "sim" },
                    onSipAudioClick = { events += "audio" },
                    onSipVideoClick = { events += "video" }
                )
            }
        }

        assertSipAudioVideoDescriptionsAndClicks(events)
    }

    @Test
    fun sipAudioVideoButtonsPillsExposePlainDescriptionsAndFireCallbacks() {
        // MATERIAL_PILLS takes the pill branch of DialpadSipAudioVideoButtons
        // (SipCallActionButton, like DialpadDualCallButtons).
        val events = mutableListOf<String>()
        setSipAudioVideoContent(DialpadSkin.MATERIAL_PILLS, events)

        assertSipAudioVideoDescriptionsAndClicks(events)
    }

    @Test
    fun sipAudioVideoButtonsCirclesExposePlainDescriptionsAndFireCallbacks() {
        // MINIMAL_FLAT takes the circle branch (SipCircleActionButton icon
        // contentDescription); CLASSIC_CIRCLES shares that branch and
        // OUTLINE_OLED shares the pill branch tested above.
        val events = mutableListOf<String>()
        setSipAudioVideoContent(DialpadSkin.MINIMAL_FLAT, events)

        assertSipAudioVideoDescriptionsAndClicks(events)
    }

    @Test
    fun dialpadKeysMergeDigitAndLettersIntoTheClickableNode() {
        // #8 census follow-up: a dialpad key is one TalkBack focus stop.
        // The digit and its letter sub-label merge into the clickable
        // node's text instead of surfacing as separate text nodes.
        val taps = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                DialpadKeypadRows(
                    skin = DialpadSkin.CLASSIC_CIRCLES,
                    onKeyTap = { taps += it.digit },
                    onKeyLongPress = {}
                )
            }
        }

        val key2 = composeRule.onNodeWithTag("dialpad_key_2")
        key2.assertHasClickAction()
        val texts = key2.fetchSemanticsNode().config[SemanticsProperties.Text]
            .map { it.text }
        assertTrue("merged key text should carry the digit: $texts", texts.any { it.contains("2") })
        assertTrue("merged key text should carry the letters: $texts", texts.any { it.contains("ABC") })

        key2.performClick()
        assertEquals(listOf("2"), taps)
    }

    private fun setSipAudioVideoContent(skin: DialpadSkin, events: MutableList<String>) {
        composeRule.setContent {
            MaterialTheme {
                DialpadSipAudioVideoButtons(
                    skin = skin,
                    enabled = true,
                    onAudioClick = { events += "audio" },
                    onVideoClick = { events += "video" }
                )
            }
        }
    }

    private fun assertSipAudioVideoDescriptionsAndClicks(events: MutableList<String>) {
        // Exact plain-text descriptions: with the pre-#524 isolateLtr()
        // wrapping these looked up "Call via SIP: ⁦Audio⁩" instead and
        // the exact-match lookups below found nothing.
        composeRule.onNodeWithContentDescription("Call via SIP: Audio")
            .assertHasClickAction()
            .performClick()
        assertEquals(listOf("audio"), events)

        composeRule.onNodeWithContentDescription("Call via SIP: Video")
            .assertHasClickAction()
            .performClick()
        assertEquals(listOf("audio", "video"), events)

        // The wrapped form must not be what is exposed.
        composeRule.onNodeWithContentDescription("Call via SIP: \u2066Audio\u2069")
            .assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Call via SIP: \u2066Video\u2069")
            .assertDoesNotExist()
    }
}
