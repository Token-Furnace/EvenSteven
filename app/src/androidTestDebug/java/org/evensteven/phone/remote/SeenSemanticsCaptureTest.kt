package org.evensteven.phone.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import org.evensteven.remotecontrol.SeenScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Slice A capture proof (#489): a live Compose semantics tree converts
 * to the canonical seen DTO (feature-api SeenScreenJsonModel) carrying
 * stable refs, text and toggle state. Emulator execution is the VM136
 * leg; this file compiles into assembleDebugAndroidTest and runs there.
 */
class SeenSemanticsCaptureTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun taggedTreeExportsStableRefsTextAndToggleState() {
        composeRule.setContent {
            Column {
                Button(onClick = {}, modifier = Modifier.testTag("probe_button")) {
                    Text("Probe")
                }
                Switch(
                    checked = true,
                    onCheckedChange = {},
                    modifier = Modifier.testTag("probe_switch"),
                )
            }
        }
        composeRule.waitForIdle()

        val root = composeRule.onRoot(useUnmergedTree = true)
            .fetchSemanticsNode()
            .toSeenNode()
        val snapshot = SeenScreenSnapshot(
            capturedAtMs = 1L,
            activityName = "probe",
            remoteControlActive = false,
            root = root,
        )
        val json = snapshot.toCanonicalJson()

        val button = snapshot.findByTestTag("probe_button")
        assertNotNull("probe_button exported", button)
        assertEquals("probe_button", button?.nodeId)
        assertEquals("button", button?.role)
        assertEquals(true, button?.clickable)

        val toggle = snapshot.findByTestTag("probe_switch")
        assertNotNull("probe_switch exported", toggle)
        assertEquals(true, toggle?.checked)

        assertTrue(json.contains("probe_button"))
        assertTrue(json.contains("Probe"))
    }

    /**
     * Steve 22:25Z rule: real button pushes cross-checked against seen
     * JSON. A genuine semantics tap (the same handler a finger triggers)
     * must be visible in the next capture under the same stable ref.
     */
    @Test
    fun realTapIsVisibleInNextSeenCapture() {
        composeRule.setContent {
            var tapped by remember { mutableStateOf(false) }
            Column {
                Button(
                    onClick = { tapped = true },
                    modifier = Modifier.testTag("probe_action"),
                ) {
                    Text(if (tapped) "Tapped" else "Idle")
                }
                Text(if (tapped) "state:tapped" else "state:idle")
            }
        }
        composeRule.waitForIdle()

        fun seenJson(): String {
            val root = composeRule.onRoot(useUnmergedTree = true)
                .fetchSemanticsNode()
                .toSeenNode()
            return SeenScreenSnapshot(
                capturedAtMs = 1L,
                activityName = "probe",
                remoteControlActive = false,
                root = root,
            ).toCanonicalJson()
        }

        val before = seenJson()
        assertTrue(before.contains("state:idle"))
        assertTrue(before.contains("probe_action"))

        // Real tap through the semantics click path (same handler as touch).
        composeRule.onNodeWithTag("probe_action").performClick()
        composeRule.waitForIdle()

        val after = seenJson()
        assertTrue(after.contains("state:tapped"))
        assertTrue(after.contains("probe_action"))
    }

    @Test
    fun realSwitchTapFlipsCheckedInSeen() {
        composeRule.setContent {
            var checked by remember { mutableStateOf(true) }
            Switch(
                checked = checked,
                onCheckedChange = { checked = it },
                modifier = Modifier.testTag("probe_switch"),
            )
        }
        composeRule.waitForIdle()

        fun seenChecked(): Boolean? {
            val root = composeRule.onRoot(useUnmergedTree = true)
                .fetchSemanticsNode()
                .toSeenNode()
            val snapshot = SeenScreenSnapshot(
                capturedAtMs = 1L,
                activityName = "probe",
                remoteControlActive = false,
                root = root,
            )
            return snapshot.findByTestTag("probe_switch")?.checked
        }

        assertEquals(true, seenChecked())
        composeRule.onNodeWithTag("probe_switch").performClick()
        composeRule.waitForIdle()
        assertEquals(false, seenChecked())
    }
}
