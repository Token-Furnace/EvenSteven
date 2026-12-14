package org.evensteven.phone.ui.incall

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performSemanticsAction
import org.evensteven.phone.R
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [32])
class InCallKeypadAccessibilityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun actualScreenExposesOneActionableKeypadLabelAndPreservesCallbacks() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val keypad = activity.getString(R.string.keypad)
            val end = activity.getString(R.string.hangup)
            val callbacks = mutableListOf<String>()
            var opened by mutableStateOf(false)
            activity.setContent {
                PixelInCallScreen(
                    call = UnifiedCallInfo(
                        callId = "synthetic",
                        transportType = CallTransportType.SIP,
                        lineId = null,
                        lineLabel = "Synthetic",
                        remoteNumber = "fixture",
                        remoteName = "Synthetic",
                        isIncoming = false,
                        phase = CallPhase.ACTIVE,
                    ),
                    secondary = null,
                    isOled = false,
                    showKeypad = opened,
                    onToggleKeypad = { callbacks += "keypad"; opened = !opened },
                    onAnswer = {},
                    onAnswerVideo = {},
                    onDecline = {},
                    onHangup = { callbacks += "end" },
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
                    onDtmfDigit = { callbacks += it.toString() },
                )
            }
            val label = hasText(keypad) or hasContentDescription(keypad)
            val labeledNodes = compose.onAllNodes(label, useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("Duplicate Keypad semantics on the real control and caption",
                1, labeledNodes.size)
            val action = hasContentDescription(keypad) and hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
            compose.onAllNodes(action, useUnmergedTree = true).assertCountEquals(1)
            compose.onNode(action).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            val five = hasText("5") and hasClickAction()
            compose.onAllNodes(five).assertCountEquals(1)
            compose.onNode(five).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            val hangup = hasContentDescription(end) and hasClickAction()
            compose.onAllNodes(hangup).assertCountEquals(1)
            compose.onNode(hangup).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            compose.runOnIdle { assertEquals(listOf("keypad", "5", "end"), callbacks) }
        } finally {
            controller.close()
        }
    }
}
