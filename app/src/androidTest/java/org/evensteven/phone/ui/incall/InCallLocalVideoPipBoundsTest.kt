package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.CallProblem
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #1205: with own video on the local camera PiP preview is placed below the
 * call header, so it never covers the call quality button - with and without
 * a one-line call problem notice.
 */
class InCallLocalVideoPipBoundsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var problems by mutableStateOf(emptyList<CallProblem>())
    private val normal = DpSize(411.dp, 700.dp)

    @Test fun previewOnA360x780Phone() = previewStaysClear(DpSize(360.dp, 780.dp), mustShow = true)
    @Test fun previewOnA411x914Phone() = previewStaysClear(DpSize(411.dp, 914.dp), mustShow = true)

    /** Too little room here with a problem line: the preview may go away, but never cover the button. */
    @Test fun previewOnAShortScreen() = previewStaysClear(normal, mustShow = false)

    private fun previewStaysClear(size: DpSize, mustShow: Boolean) {
        show(size)
        assertPreviewBelowStatsButton("$size without call problem", mustShow)
        problems = listOf(CallProblem.LOSS_SENDING)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("incall_problem_line").assertExists()
        assertPreviewBelowStatsButton("$size with call problem", mustShow)
    }

    private fun assertPreviewBelowStatsButton(state: String, mustShow: Boolean) {
        composeRule.waitForIdle()
        val preview = composeRule.onNodeWithTag("incall_local_video_pip").fetchSemanticsNode().boundsInRoot
        val button = composeRule.onNodeWithTag("incall_stats_button").fetchSemanticsNode().boundsInRoot
        println("PIP $state: preview $preview button $button")
        if (mustShow) assertTrue("$state: no preview", !preview.isEmpty)
        if (!preview.isEmpty) {
            assertTrue("$state: preview $preview covers the stats button $button", preview.top >= button.bottom)
        }
    }

    private fun show(size: DpSize) {
        val screen = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics
        val density = minOf(1.5f, screen.widthPixels / size.width.value, screen.heightPixels / size.height.value)
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1f)) {
                MaterialTheme {
                    Box(
                        Modifier.requiredSize(size.width, size.height).testTag("window")
                            .consumeWindowInsets(WindowInsets.systemBars).padding(top = 24.dp)
                    ) {
                        PixelInCallScreen(
                            eventsSink = AppSeamEvenStevenEventSink,
                            call = UnifiedCallInfo(
                                callId = "call-1",
                                transportType = CallTransportType.SIP,
                                lineId = null,
                                lineLabel = "Office line with a long name",
                                remoteNumber = "+15550100",
                                remoteName = "Alexandra Longname-Featherstonehaugh",
                                isIncoming = false,
                                phase = CallPhase.ACTIVE,
                                audioRoute = AudioRoute.EARPIECE,
                                availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
                                localVideoEnabled = true,
                                remoteVideoEnabled = true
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
                            callProblems = problems,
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
}
