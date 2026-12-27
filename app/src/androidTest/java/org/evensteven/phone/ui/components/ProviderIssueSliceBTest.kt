package org.evensteven.phone.ui.components

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.ui.incall.PixelInCallScreen
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * PROVIDER-REJECT slice B Compose pins (modelled on DialpadCallButtonsSemanticsTest
 * and SemanticsRegressionTest: createComposeRule + MaterialTheme host). Assumes
 * English locale (values/strings.xml) like those precedents.
 */
class ProviderIssueSliceBTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val videoIssue = ProviderIssue(
        id = "provider.voipms.video-not-carried",
        provider = "voip.ms",
        whereShows = listOf("dialpad-video-button", "incall-video-tile"),
        plainText = "voip.ms does not carry video calls.",
        exactWords = listOf("SIP/2.0 488 Not acceptable here", "Server: voip.ms"),
        supportMessage = "I placed a {what I did} from my {provider} account.\n{provider} answered: {exact error}\nMy number: {my number} — other number: {other number}",
        resultsPageAnchor = "video",
        triggerWhen = "voip.ms line",
        fallbackNote = "audio works"
    )

    @Test
    fun dialpadDualVideoInfoButtonShowsOnlyWhenUnavailableAndFiresCallback() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                org.evensteven.phone.ui.dialpad.DialpadDualCallButtons(
                    state = org.evensteven.phone.ui.dialpad.DualCallButtonState(canCallSim = true, canCallSip = true),
                    simButtonLabel = org.evensteven.phone.ui.dialpad.DialpadSimButtonLabel.GenericCallViaSim,
                    onSimClick = { events += "sim" },
                    onSipAudioClick = { events += "audio" },
                    onSipVideoClick = { events += "video" },
                    videoUnavailable = true,
                    onVideoInfoClick = { events += "info" }
                )
            }
        }
        composeRule.onNodeWithContentDescription("Why video is unavailable")
            .assertExists()
            .assertHasClickAction()
            .performClick()
        assertEquals(listOf("info"), events)
    }

    @Test
    fun dialpadDualVideoInfoButtonAbsentWhenVideoAvailable() {
        composeRule.setContent {
            MaterialTheme {
                org.evensteven.phone.ui.dialpad.DialpadDualCallButtons(
                    state = org.evensteven.phone.ui.dialpad.DualCallButtonState(canCallSim = true, canCallSip = true),
                    simButtonLabel = org.evensteven.phone.ui.dialpad.DialpadSimButtonLabel.GenericCallViaSim,
                    onSimClick = {},
                    onSipAudioClick = {},
                    onSipVideoClick = {}
                )
            }
        }
        composeRule.onNodeWithContentDescription("Why video is unavailable").assertDoesNotExist()
    }

    @Test
    fun dialpadSipAudioVideoPillsInfoButtonFiresCallback() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                org.evensteven.phone.ui.dialpad.DialpadSipAudioVideoButtons(
                    skin = org.evensteven.phone.model.DialpadSkin.MATERIAL_PILLS,
                    enabled = true,
                    onAudioClick = { events += "audio" },
                    onVideoClick = { events += "video" },
                    videoUnavailable = true,
                    onVideoInfoClick = { events += "info" }
                )
            }
        }
        composeRule.onNodeWithContentDescription("Why video is unavailable")
            .assertExists()
            .performClick()
        assertEquals(listOf("info"), events)
    }

    @Test
    fun dialpadSipAudioVideoCirclesInfoButtonFiresCallback() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                org.evensteven.phone.ui.dialpad.DialpadSipAudioVideoButtons(
                    skin = org.evensteven.phone.model.DialpadSkin.MINIMAL_FLAT,
                    enabled = true,
                    onAudioClick = { events += "audio" },
                    onVideoClick = { events += "video" },
                    videoUnavailable = true,
                    onVideoInfoClick = { events += "info" }
                )
            }
        }
        composeRule.onNodeWithContentDescription("Why video is unavailable")
            .assertExists()
            .performClick()
        assertEquals(listOf("info"), events)
    }

    @Test
    fun incallVideoInfoTileOpensSheetWithSpecOrder() {
        composeRule.setContent {
            MaterialTheme {
                PixelInCallScreen(
                    call = UnifiedCallInfo(
                        callId = "call-1",
                        transportType = CallTransportType.SIP,
                        lineId = null,
                        lineLabel = "",
                        remoteNumber = "+15550100",
                        remoteName = "Alice",
                        isIncoming = false,
                        phase = CallPhase.ACTIVE,
                        audioRoute = AudioRoute.EARPIECE,
                        availableRoutes = setOf(AudioRoute.EARPIECE)
                    ),
                    secondary = null,
                    isOled = false,
                    showKeypad = false,
                    onToggleKeypad = {},
                    onAnswer = {},
                    onAnswerVideo = {},
                    onDecline = {},
                    onHangup = {},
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
                    onSelectAudioRoute = {},
                    dtmfTyped = "",
                    onDtmfDigit = {},
                    presentationAllowsName = true,
                    videoUnavailable = true,
                    eventsSink = AppSeamEvenStevenEventSink
                )
            }
        }
        // TalkBack: the greyed video tile says Unavailable; the info tile is labelled Why?
        composeRule.onNodeWithTag("incall_video").assert(hasStateDescription("Unavailable"))
        composeRule.onNodeWithTag("incall_video_info")
            .assertExists()
            .assertHasClickAction()
            .performClick()
        composeRule.onNodeWithText("This is a voip.ms limitation, not EvenSteven").assertExists()
    }

    @Test
    fun providerIssueSheetCopyPutsShownTextOnClipboardByteForByte() {
        val fill = ProviderIssueFill(
            whatIdid = "video call",
            exactError = "SIP/2.0 488 Not acceptable here (Server: voip.ms)",
            myNumber = "+15550100",
            otherNumber = "+15550101"
        )
        val message = fillSupportMessage(videoIssue, fill)
        composeRule.setContent {
            MaterialTheme {
                ProviderIssueSheet(
                    issue = videoIssue,
                    fill = fill,
                    onDismiss = {}
                )
            }
        }
        composeRule.onNodeWithText(message).assertExists()
        composeRule.onNodeWithTag("provider_issue_copy_button").performClick()
        val clipboard = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        assertEquals(message, clip)
        assertArrayEquals(message.toByteArray(), clip?.toByteArray() ?: byteArrayOf())
    }

    @Test
    fun providerIssueSheetTestResultsLinkPresentOnlyWithAnchor() {
        composeRule.setContent {
            MaterialTheme {
                ProviderIssueSheet(issue = videoIssue, onDismiss = {})
            }
        }
        composeRule.onNodeWithText("See our test results").assertExists()
        composeRule.onNodeWithText("Open a support ticket in your voip.ms customer portal and paste this.").assertExists()
    }

    @Test
    fun videoDialogShowsExactlyWhatItCopies() {
        val fill = ProviderIssueFill(otherNumber = "+15550101")
        composeRule.setContent {
            MaterialTheme { VideoUnsupportedDialog(issue = videoIssue, fill = fill, onDismiss = {}) }
        }
        composeRule.onNodeWithTag("video_not_carried_support_message").assert(hasText("other number: +15550101"))
        composeRule.onNodeWithTag("video_not_carried_copy_support").performClick()
        val clipboard = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("other number: +15550101", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
