package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.R
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.data.callerLabelKey
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.telecom.PersonalLabels
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** #37: a labelled caller always shows number and label, also when a contact name is the title. */
class PersonalLabelOnCallScreensTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val number = "+15550100"
    private val contact = "Test Contact"
    private var call by mutableStateOf(callOf(CallPhase.ACTIVE))
    private val before = PersonalLabels.all.value

    @Before fun label() = PersonalLabels.publish(mapOf(callerLabelKey(number) to "Spam"))
    @After fun restore() = PersonalLabels.publish(before)

    private fun callOf(phase: CallPhase, saved: Boolean = true) = UnifiedCallInfo(
        callId = "call-1",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = number,
        remoteName = if (saved) contact else number,
        nameSource = if (saved) CallerNameSource.CONTACT else CallerNameSource.NUMBER,
        isIncoming = phase == CallPhase.INCOMING,
        phase = phase,
    )

    private val otherCall = SecondaryCallInfo(
        callId = "call-2",
        transportType = CallTransportType.CELLULAR,
        remoteName = contact,
        nameSource = CallerNameSource.CONTACT,
        remoteNumber = number,
        phase = CallPhase.ON_HOLD,
        lineLabel = "SIM 1",
    )

    private val words = LiveCaptions(
        callKey = "call-1",
        state = CaptionsState.LIVE,
        segments = listOf(CaptionSegment(1, CaptionDirection.FAR, CaptionKind.FINAL, "Sample line", 1)),
        partials = emptyMap(),
    )

    private fun show(
        first: UnifiedCallInfo,
        size: DpSize = DpSize(411.dp, 700.dp),
        keypad: Boolean = false,
        captions: LiveCaptions? = null,
        secondary: SecondaryCallInfo? = null,
    ) {
        call = first
        val screen = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
        val density = minOf(1.5f, screen.widthPixels / size.width.value, screen.heightPixels / size.height.value)
        composeRule.setContent {
            SimulatedWindow(size, Density(density, fontScale = 1f)) {
                MaterialTheme {
                    Box(Modifier.requiredSize(size.width, size.height)) {
                        PixelInCallScreen(
                            eventsSink = AppSeamEvenStevenEventSink,
                            call = call,
                            captions = captions,
                            secondary = secondary,
                            isOled = false,
                            showKeypad = keypad,
                            onToggleKeypad = {},
                            onAnswer = {},
                            onAnswerVideo = {},
                            onDecline = {},
                            onHangup = {},
                            onToggleMute = {},
                            onToggleHold = {},
                            onToggleVideo = {},
                            onRespondVideoUpgrade = {},
                            onSwitchCamera = {},
                            onBindVideoWindows = { _, _ -> },
                            onVerifyZrtp = {},
                            onLoadSipCallStats = { null },
                            onSwap = {},
                            onMerge = {},
                            onSelectAudioRoute = {},
                            dtmfTyped = "",
                            onDtmfDigit = {},
                            presentationAllowsName = true,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun assertNameNumberAndLabel() {
        composeRule.onAllNodesWithText(contact).onFirst().assertIsDisplayed()
        composeRule.onAllNodesWithText(number).onFirst().assertIsDisplayed()
        assertLabel()
    }

    private fun assertLabel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val line = context.getString(R.string.label_value_format, context.getString(R.string.caller_label_hint), "Spam")
        composeRule.onAllNodesWithText(line).onFirst().assertIsDisplayed()
    }

    @Test fun ringing() {
        show(callOf(CallPhase.INCOMING))
        assertNameNumberAndLabel()
        // The screen's own number line is enough here.
        composeRule.onNodeWithTag("call_labelled_number").assertDoesNotExist()
    }

    @Test fun ringingInLowLandscape() {
        show(callOf(CallPhase.INCOMING), DpSize(740.dp, 360.dp))
        assertNameNumberAndLabel()
        // Proof of the compact layout: only there the label line draws the number while it rings.
        composeRule.onNodeWithTag("call_labelled_number").assertIsDisplayed()
    }

    @Test fun inCall() {
        show(callOf(CallPhase.ACTIVE))
        assertNameNumberAndLabel()
    }

    @Test fun keypadOpen() {
        show(callOf(CallPhase.ACTIVE), keypad = true)
        assertNameNumberAndLabel()
        composeRule.onNodeWithTag("incall_hangup_button").assertIsDisplayed()
    }

    @Test fun transcriptOpen() {
        show(callOf(CallPhase.ACTIVE), captions = words)
        assertNameNumberAndLabel()
        composeRule.onNodeWithTag("incall_hangup_button").assertIsDisplayed()
    }

    @Test fun secondCallCard() {
        show(callOf(CallPhase.ACTIVE).copy(remoteNumber = "+15550199", remoteName = "Somebody"), secondary = otherCall)
        assertNameNumberAndLabel()
    }

    @Test fun waitingCallCard() {
        show(
            callOf(CallPhase.ACTIVE).copy(
                transportType = CallTransportType.SIP, remoteNumber = "+15550199", remoteName = "Somebody"
            ),
            secondary = otherCall.copy(phase = CallPhase.INCOMING),
        )
        assertNameNumberAndLabel()
    }

    @Test fun videoCall() {
        show(
            callOf(CallPhase.ACTIVE).copy(
                transportType = CallTransportType.SIP, isVideoCall = true, localVideoEnabled = true
            )
        )
        composeRule.onNodeWithTag("incall_video_status").assertIsDisplayed()
        assertNameNumberAndLabel()
        composeRule.onAllNodesWithTag("call_labelled_number").onFirst().assertIsDisplayed()
    }

    @Test fun contactNameArrivingLateKeepsNumberAndLabel() {
        show(callOf(CallPhase.ACTIVE, saved = false), keypad = true)
        composeRule.onAllNodesWithText(number).onFirst().assertIsDisplayed()
        assertLabel()
        composeRule.onNodeWithTag("call_labelled_number").assertDoesNotExist()
        composeRule.runOnIdle { call = callOf(CallPhase.ACTIVE) }
        composeRule.waitForIdle()
        assertNameNumberAndLabel()
    }

    @Test fun removedLabelDisappearsDuringTheCall() {
        show(callOf(CallPhase.ACTIVE))
        assertLabel()
        composeRule.runOnIdle { PersonalLabels.publish(emptyMap()) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("call_personal_label").assertDoesNotExist()
    }

    /** The shared line as the return-to-call banner and the cards use it. */
    @Test fun sharedLineDrawsTheNumberUnderAContactName() {
        composeRule.setContent {
            MaterialTheme {
                Column {
                    val peer = rememberPeer(callOf(CallPhase.ACTIVE))
                    Text(peer.titleOrUnknown())
                    PersonalLabelLine(peer)
                }
            }
        }
        assertNameNumberAndLabel()
    }
}
