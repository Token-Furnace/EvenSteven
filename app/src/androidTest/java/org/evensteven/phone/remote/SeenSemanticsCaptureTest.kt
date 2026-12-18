package org.evensteven.phone.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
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
}
