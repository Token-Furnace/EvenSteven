package org.evensteven.phone.ui.incall

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test

/** Compose semantics checks for in-call keypad and control tiles. */
class InCallControlsA11yTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun dtmf_keys_are_named_buttons() {
        compose.setContent { InCallDtmfKeypad {} }
        for (key in "0123456789*#") {
            compose.onNodeWithContentDescription(key.toString()).assertHasClickAction()
        }
    }

    @Test
    fun dtmf_keys_survive_narrow_large_font() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                Box(Modifier.width(280.dp)) { InCallDtmfKeypad {} }
            }
        }
        compose.onNodeWithContentDescription("5").assertHasClickAction()
    }

    @Test
    fun incoming_answer_and_decline_survive_narrow_large_font() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                Box(Modifier.width(280.dp)) {
                    IncomingCallButtons(onDecline = {}, onAnswer = {})
                }
            }
        }
        compose.onNodeWithText("Decline").assertHasClickAction()
        compose.onNodeWithText("Answer").assertHasClickAction()
    }

    @Test
    fun hangup_is_named_and_clickable() {
        compose.setContent { HangupButton(onHangup = {}) }
        compose.onNodeWithContentDescription("End call").assertHasClickAction()
    }

    @Test
    fun hangup_survives_narrow_large_font() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                Box(Modifier.width(280.dp)) { HangupButton(onHangup = {}) }
            }
        }
        compose.onNodeWithContentDescription("End call").assertHasClickAction()
    }

    @Test
    fun control_tile_reports_audio_route_state() {
        compose.setContent {
            Row {
                PixelControlTile(
                    icon = Icons.Rounded.Mic,
                    label = "Speaker",
                    active = true,
                    onClick = {}
                )
            }
        }
        compose.onNodeWithText("Speaker").assertHasClickAction().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)
        )
    }

    @Test
    fun control_tile_reports_hold_state_and_disabled() {
        compose.setContent {
            Row {
                PixelControlTile(
                    icon = Icons.Rounded.Mic,
                    label = "Hold",
                    active = false,
                    enabled = false,
                    onClick = {}
                )
            }
        }
        compose.onNodeWithText("Hold").assertIsNotEnabled().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off)
        )
    }

    @Test
    fun control_tile_reports_mute_state() {
        compose.setContent {
            Row {
                PixelControlTile(
                    icon = Icons.Rounded.Mic,
                    label = "Mute",
                    active = true,
                    onClick = {}
                )
            }
        }
        compose.onNodeWithText("Mute").assertHasClickAction().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On)
        )
    }
}
