package org.evensteven.phone.ui

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import androidx.compose.ui.test.performScrollTo
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.ui.components.LinePickerDialog
import org.evensteven.phone.ui.incall.PixelControlTile
import org.evensteven.phone.ui.incall.PixelInCallScreen
import org.evensteven.phone.ui.settings.SettingsSwitchRow
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Semantics regressions owed by the #8 slices: the a11y shapes added in
 * slices 1-9 are asserted here through the merged semantics tree instead of
 * being documented only.
 *
 * Hosting: the tiles are RowScope composables, so they are wrapped in a
 * plain [Row] in a minimal host; no MainActivity is launched (it is fragile
 * on device) and no permission or real call is involved.
 */
class SemanticsRegressionTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun pixelControlTileStateDescriptionIsMergedIntoTheLabelledNode() {
        composeRule.setContent {
            MaterialTheme {
                Row {
                    PixelControlTile(
                        icon = Icons.Filled.Call,
                        label = "Mute",
                        active = true,
                        stateDescription = "On",
                        onClick = {},
                        eventsSink = AppSeamEvenStevenEventSink
                    )
                    PixelControlTile(
                        icon = Icons.Filled.Close,
                        label = "Speaker",
                        active = false,
                        stateDescription = "Off",
                        onClick = {},
                        eventsSink = AppSeamEvenStevenEventSink
                    )
                }
            }
        }

        // The icon's label CD and the on/off state live on the same merged
        // node: TalkBack reads "<label>, <state>" from one focus stop.
        composeRule.onNodeWithContentDescription("Mute")
            .assert(hasStateDescription("On"))
            .assertHasClickAction()
        composeRule.onNodeWithContentDescription("Speaker")
            .assert(hasStateDescription("Off"))

        // #8 census follow-up: the visible label below each tile is not a
        // second accessibility node — exactly one CD node per tile and no
        // separate text node carrying the label.
        composeRule.onAllNodesWithContentDescription("Mute").assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription("Speaker").assertCountEquals(1)
        composeRule.onAllNodes(hasText("Mute")).assertCountEquals(0)
        composeRule.onAllNodes(hasText("Speaker")).assertCountEquals(0)
    }

    @Test
    fun pixelControlTileWithoutStateDescriptionKeepsItsOldSemanticsShape() {
        composeRule.setContent {
            MaterialTheme {
                Row {
                    PixelControlTile(
                        icon = Icons.Filled.Call,
                        label = "Mute",
                        active = false,
                        onClick = {},
                        eventsSink = AppSeamEvenStevenEventSink
                    )
                }
            }
        }

        // Null-state tiles must not gain a StateDescription property: the
        // state description stays conditional in PixelControlTile. The tile
        // is still one merged focus stop (#8 census follow-up): the label CD
        // merges into the clickable node and no separate label text node
        // remains.
        composeRule.onNodeWithContentDescription("Mute")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            .assertHasClickAction()
        composeRule.onAllNodesWithContentDescription("Mute").assertCountEquals(1)
        composeRule.onAllNodes(hasText("Mute")).assertCountEquals(0)
    }

    @Test
    fun settingsSwitchRowIsOneToggleableStopNamedByTitle() {
        composeRule.setContent {
            MaterialTheme {
                Column {
                    SettingsSwitchRow(
                        title = "Wi-Fi calling",
                        subtitle = "Route calls over Wi-Fi",
                        checked = true,
                        onCheckedChange = {}
                    )
                    SettingsSwitchRow(
                        title = "Bluetooth",
                        subtitle = "Use a headset",
                        checked = false,
                        onCheckedChange = {}
                    )
                }
            }
        }

        // #1192: title/subtitle/Switch merge into the one toggleable row stop:
        // merged text names it, Role.Switch, and the toggled state reflects checked.
        fun row(label: String) = composeRule.onNode(
            hasText(label, substring = true) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        )
        row("Wi-Fi calling").assertIsOn()
        row("Bluetooth").assertIsOff()
        composeRule.onAllNodes(
            hasText("Wi-Fi calling", substring = true) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ).assertCountEquals(1)
    }

    @Test
    fun settingsSwitchRowClick_togglesThroughTheRowStop() {
        val toggles = mutableListOf<Boolean>()
        composeRule.setContent {
            MaterialTheme {
                SettingsSwitchRow(
                    title = "Wi-Fi calling",
                    subtitle = "Route calls over Wi-Fi",
                    checked = true,
                    onCheckedChange = { toggles += it }
                )
            }
        }

        val row = composeRule.onNode(
            hasText("Wi-Fi calling", substring = true) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        )
        row.performClick()
        assertEquals(listOf(false), toggles)
        row.performClick()
        // Toggleable emits onValueChange(!checked) per click; this host keeps
        // checked=true constant (no state feedback), so the second click
        // emits false again rather than flipping back.
        assertEquals(listOf(false, false), toggles)
    }

    @Test
    fun audioRouteTileCarriesPendingStateDescriptionWhileRequestedRouteUnconfirmed() {
        // #56 slice 2: requested Bluetooth, stale earpiece confirmation and no
        // actual observation -> the tile shows the stale route and must tell
        // TalkBack the requested route is still pending.
        composeRouteTileScreen(requested = AudioRoute.BLUETOOTH, confirmed = AudioRoute.EARPIECE)

        composeRule.onNodeWithContentDescription("Phone")
            .assert(hasStateDescription("Waiting for route"))
            .assertHasClickAction()
    }

    @Test
    fun audioRouteTileWithoutPendingKeepsItsOldSemanticsShape() {
        // No request in flight: the tile must stay exactly as before (no
        // StateDescription property at all).
        composeRouteTileScreen(requested = null, confirmed = AudioRoute.EARPIECE)

        composeRule.onNodeWithContentDescription("Phone")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

    @Test
    fun dtmfKeysMergeDigitIntoOneClickableNode() {
        // #8 follow-up: each in-call DTMF key is one TalkBack stop whose
        // merged text is the digit (the keypad shows for ACTIVE calls).
        val digits = mutableListOf<Char>()
        composeRouteTileScreen(
            requested = null,
            confirmed = AudioRoute.EARPIECE,
            showKeypad = true,
            onDtmfDigit = { digits += it }
        )

        val key5 = composeRule.onNodeWithTag("incall_dtmf_key_5")
        key5.assertHasClickAction()
        val texts = key5.fetchSemanticsNode().config[SemanticsProperties.Text]
            .map { it.text }
        assertTrue("merged DTMF key text should carry the digit: $texts", texts.any { it.contains("5") })

        // Below the fold on a phone held sideways.
        key5.performScrollTo().performClick()
        assertEquals(listOf('5'), digits)
    }

    @Test
    fun linePickerRowsMergeLabelIntoOneClickableNode() {
        // #8 follow-up: a line-picker row is one TalkBack stop reading the
        // line label (and sub-label), and activating that merged node
        // selects the line. The Cancel TextButton keeps its own merged
        // semantics by construction.
        val simId = CallLineId.Sim(
            "com.android.phone",
            "com.android.phone.TelephonyConnectionService",
            "sim_sub_1",
            0
        )
        var selected: CallLineId? = null
        composeRule.setContent {
            MaterialTheme {
                LinePickerDialog(
                    targetDisplay = "5550100",
                    lines = AvailableLinesSnapshot(
                        sims = listOf(
                            SimLineDescriptor(simId, 0, "Carrier A", customName = "Personal")
                        ),
                        sips = emptyList()
                    ),
                    onSelectLine = { selected = it },
                    onDismiss = {}
                )
            }
        }

        composeRule.onNode(hasText("Personal", substring = true))
            .assertHasClickAction()
            .performClick()
        assertEquals(simId, selected)
    }

    @Test
    fun linePickerForAWaitingCall_ignoresATapOutside_andBackClosesItOnce() {
        // #895: closing this question ends the waiting call.
        val open = mutableStateOf(true)
        var closed = 0
        composeRule.setContent {
            MaterialTheme {
                if (open.value) LinePickerDialog(
                    targetDisplay = "5550100",
                    lines = AvailableLinesSnapshot(sims = emptyList(), sips = emptyList()),
                    dismissOnClickOutside = false,
                    onSelectLine = {},
                    onDismiss = { closed++; open.value = false }
                )
            }
        }
        composeRule.waitForIdle()
        val device = InstrumentationRegistry.getInstrumentation()
        val screen = device.targetContext.resources.displayMetrics
        val down = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEach { action ->
            val tap = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                screen.widthPixels / 2f, screen.heightPixels * 0.12f, 0)
            device.sendPointerSync(tap)
            tap.recycle()
        }
        composeRule.waitForIdle()
        assertEquals("a tap outside must leave the question", 0, closed)
        assertTrue(open.value)

        device.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.waitForIdle()
        assertEquals(1, closed)
    }

    private fun composeRouteTileScreen(
        requested: AudioRoute?,
        confirmed: AudioRoute?,
        showKeypad: Boolean = false,
        onDtmfDigit: (Char) -> Unit = {}
    ) {
        composeRule.setContent {
            MaterialTheme {
                PixelInCallScreen(
                    eventsSink = AppSeamEvenStevenEventSink,
                    call = UnifiedCallInfo(
                        callId = "call-1",
                        transportType = CallTransportType.CELLULAR,
                        lineId = null,
                        lineLabel = "",
                        remoteNumber = "+15550100",
                        remoteName = "Alice",
                        isIncoming = false,
                        phase = CallPhase.ACTIVE,
                        audioRoute = AudioRoute.EARPIECE,
                        availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
                        requestedAudioRoute = requested,
                        confirmedAudioRoute = confirmed
                    ),
                    secondary = null,
                    isOled = false,
                    showKeypad = showKeypad,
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
                    onSelectAudioRoute = { _ -> },
                    dtmfTyped = "",
                    onDtmfDigit = onDtmfDigit,
                    presentationAllowsName = true,
                )
            }
        }
    }
}
