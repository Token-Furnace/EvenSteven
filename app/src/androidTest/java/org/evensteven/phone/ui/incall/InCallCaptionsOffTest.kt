package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.AudioRoute
import org.junit.Rule
import org.junit.Test

/** #834 NPU gate: with captions off the in-call captions region composes nothing, slow-phone question included. */
class InCallCaptionsOffTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun captionsOff_regionAndSlowPhoneQuestion_areAbsent() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    PixelInCallScreen(
                        eventsSink = AppSeamEvenStevenEventSink,
                        call = UnifiedCallInfo(
                            callId = "call-1",
                            transportType = CallTransportType.SIP,
                            lineId = null,
                            lineLabel = "Office line",
                            remoteNumber = "+15550100",
                            remoteName = "Alexandra",
                            isIncoming = false,
                            phase = CallPhase.ACTIVE,
                            audioRoute = AudioRoute.EARPIECE,
                            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
                            incomingVideoOffer = false,
                            zrtpSasToken = "abcd",
                        ),
                        captions = null,
                        captionPlan = null,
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
                        onEndParticipant = {},
                        onMerge = {},
                        onSelectAudioRoute = { _ -> },
                        dtmfTyped = "",
                        onDtmfDigit = {},
                        presentationAllowsName = true,
                    )
                }
            }
        }

        composeRule.onAllNodesWithTag("incall_captions_region").assertCountEquals(0)
        composeRule.onAllNodesWithTag("incall_slow_captions").assertCountEquals(0)
        composeRule.onNodeWithTag("incall_hangup_button").assertExists()
    }
}
