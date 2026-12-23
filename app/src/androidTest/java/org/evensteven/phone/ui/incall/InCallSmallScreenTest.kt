package org.evensteven.phone.ui.incall

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #1083: on a small window with a large font, hang up (and Answer/Decline
 * while ringing) stay fully on screen and tappable.
 */
class InCallSmallScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val portrait = DpSize(320.dp, 480.dp)
    private val landscape = DpSize(533.dp, 320.dp)
    private var pressed = ""
    private val normal = DpSize(411.dp, 700.dp)
    private val sampleTranscript = LiveCaptions(
        callKey = "call-1",
        state = CaptionsState.LIVE,
        segments = (1L..8L).map {
            CaptionSegment(
                seq = it,
                direction = if (it % 2 == 0L) CaptionDirection.NEAR else CaptionDirection.FAR,
                kind = CaptionKind.FINAL,
                text = "Sample transcript line number $it of this call",
                tMs = it
            )
        },
        partials = emptyMap()
    )

    private fun transcriptKeepsControls(name: String, size: DpSize) {
        show(size, CallPhase.ACTIVE, transcript = true)
        capture(name)
        composeRule.onNodeWithTag("incall_captions_region").assertExists()
        composeRule.onNodeWithTag("incall_captions_list").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("incall_captions_list").assertIsDisplayed()
        val text = composeRule.onNodeWithTag("incall_captions_region").getUnclippedBoundsInRoot()
        val hangUp = composeRule.onNodeWithTag("incall_hangup_button").getUnclippedBoundsInRoot()
        assertTrue("transcript $text runs into the controls $hangUp", text.bottom <= hangUp.top)
        composeRule.onNodeWithTag("incall_audio_route").assertIsDisplayed()
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    @Test fun transcriptSmall() = transcriptKeepsControls("transcript_small", portrait)
    @Test fun transcriptNormal() = transcriptKeepsControls("transcript_normal", normal)

    private fun show(
        size: DpSize,
        phase: CallPhase,
        keypad: Boolean = false,
        transcript: Boolean = false
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1.5f, fontScale = 2f)) {
                MaterialTheme {
                    Box(Modifier.requiredSize(size.width, size.height).testTag("window")) {
                        PixelInCallScreen(
                            call = UnifiedCallInfo(
                                callId = "call-1",
                                transportType = CallTransportType.SIP,
                                lineId = null,
                                lineLabel = "Office line with a long name",
                                remoteNumber = "+15550100",
                                remoteName = "Alexandra Longname-Featherstonehaugh",
                                isIncoming = phase == CallPhase.INCOMING,
                                phase = phase,
                                audioRoute = AudioRoute.EARPIECE,
                                availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
                                incomingVideoOffer = phase == CallPhase.INCOMING,
                                zrtpSasToken = "abcd"
                            ),
                            captions = if (transcript) sampleTranscript else null,
                            secondary = null,
                            isOled = false,
                            showKeypad = keypad,
                            onToggleKeypad = {},
                            onAnswer = { pressed = "answer" },
                            onAnswerVideo = { pressed = "video" },
                            onDecline = { pressed = "decline" },
                            onHangup = { pressed = "hangup" },
                            onToggleMute = {},
                            onToggleHold = {},
                            onToggleVideo = {},
                            onRespondVideoUpgrade = { _ -> },
                            onSwitchCamera = {},
                            onBindVideoWindows = { _, _ -> },
                            onVerifyZrtp = { _ -> },
                            onLoadSipCallStats = { null },
                            onSwap = {},
                            onMerge = {},
                            onSelectAudioRoute = { _ -> },
                            dtmfTyped = "",
                            onDtmfDigit = {},
                            presentationAllowsName = true
                        )
                    }
                }
            }
        }
    }

    private fun assertPressable(tag: String, expected: String, minHeightDp: Int) {
        val window = composeRule.onNodeWithTag("window").getUnclippedBoundsInRoot()
        val node = composeRule.onNodeWithTag(tag)
        node.assertHeightIsAtLeast(minHeightDp.dp)
        val b = node.getUnclippedBoundsInRoot()
        assertTrue(
            "$tag $b outside the window $window",
            b.left >= window.left && b.top >= window.top &&
                b.right <= window.right && b.bottom <= window.bottom
        )
        node.performClick()
        composeRule.runOnIdle { assertEquals(expected, pressed) }
    }

    private fun capture(name: String) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        File(dir, "$name.png").outputStream().use {
            composeRule.onNodeWithTag("window").captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun hangUpStays(name: String, size: DpSize, phase: CallPhase, keypad: Boolean = false) {
        show(size, phase, keypad)
        capture(name)
        assertPressable("incall_hangup_button", "hangup", 60)
    }

    private fun ringingButtonsStay(name: String, size: DpSize) {
        show(size, CallPhase.INCOMING)
        capture(name)
        assertPressable("incall_decline_button", "decline", 48)
        assertPressable("incall_answer_button", "answer", 48)
        assertPressable("incall_answer_video_button", "video", 48)
    }

    @Test fun activeSmallPortrait() = hangUpStays("active_portrait", portrait, CallPhase.ACTIVE)
    @Test fun activeSmallLandscape() = hangUpStays("active_landscape", landscape, CallPhase.ACTIVE)
    @Test fun heldSmallPortrait() = hangUpStays("held_portrait", portrait, CallPhase.ON_HOLD)
    @Test fun heldSmallLandscape() = hangUpStays("held_landscape", landscape, CallPhase.ON_HOLD)
    @Test fun keypadSmallPortrait() = hangUpStays("keypad_portrait", portrait, CallPhase.ACTIVE, keypad = true)
    @Test fun keypadSmallLandscape() = hangUpStays("keypad_landscape", landscape, CallPhase.ACTIVE, keypad = true)
    @Test fun connectingSmallPortrait() = hangUpStays("connecting_portrait", portrait, CallPhase.CONNECTING)
    @Test fun ringingSmallPortrait() = ringingButtonsStay("ringing_portrait", portrait)
    @Test fun ringingSmallLandscape() = ringingButtonsStay("ringing_landscape", landscape)
}
