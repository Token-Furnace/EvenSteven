package org.evensteven.phone.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.MaterialTheme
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
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.ui.incall.PixelControlTile
import org.evensteven.phone.ui.incall.PixelInCallScreen
import org.evensteven.phone.ui.settings.SettingsSwitchRow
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
                        onClick = {}
                    )
                    PixelControlTile(
                        icon = Icons.Filled.Close,
                        label = "Speaker",
                        active = false,
                        stateDescription = "Off",
                        onClick = {}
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
                        onClick = {}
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
    fun settingsSwitchRowCarriesTheTitleAsTheSwitchContentDescription() {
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

        // Title/subtitle are sibling texts; the switch itself must be the
        // node named by the localized title so TalkBack announces
        // "Wi-Fi calling, switch, on".
        composeRule.onNodeWithContentDescription("Wi-Fi calling")
            .assertIsOn()
        composeRule.onNodeWithContentDescription("Bluetooth")
            .assertIsOff()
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

    private fun composeRouteTileScreen(requested: AudioRoute?, confirmed: AudioRoute?) {
        composeRule.setContent {
            MaterialTheme {
                PixelInCallScreen(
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
                    onSelectAudioRoute = { _ -> },
                    dtmfTyped = "",
                    onDtmfDigit = { _ -> },
                    presentationAllowsName = true
                )
            }
        }
    }
}
