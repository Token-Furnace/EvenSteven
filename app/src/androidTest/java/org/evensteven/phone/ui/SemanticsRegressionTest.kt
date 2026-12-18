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
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import org.evensteven.phone.ui.incall.PixelControlTile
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
        // conditional semantics block in PixelControlTile stays skipped.
        composeRule.onNodeWithContentDescription("Mute")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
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
}
