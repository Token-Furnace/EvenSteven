package org.evensteven.phone.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Slice A capture proof (#489): a live Compose semantics tree converts
 * to seen-export JSON carrying stable refs, text and toggle state.
 * Emulator execution is the VM136 leg; this file compiles into
 * assembleDebugAndroidTest and runs there.
 */
class SeenSemanticsCaptureTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun SeenNode.findByRef(ref: String): SeenNode? =
        if (this.ref == ref) this else children.firstNotNullOfOrNull { it.findByRef(ref) }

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
            .toRawSeenNode()
            .toSeenNode()
        val snapshot = SeenSnapshot(
            screen = "probe",
            route = null,
            dialogStack = emptyList(),
            callState = null,
            registrations = emptyMap(),
            exportedAtMs = 1L,
            root = root,
        )
        val json = snapshot.toJson()

        val button = root.findByRef("probe_button")
        assertNotNull("probe_button exported", button)
        assertEquals("button", button?.role)
        assertEquals(true, button?.clickable)

        val toggle = root.findByRef("probe_switch")
        assertNotNull("probe_switch exported", toggle)
        assertEquals(true, toggle?.toggleState)
        assertEquals(true, toggle?.checked)

        assertTrue(json.contains("probe_button"))
        assertTrue(json.contains("Probe"))
    }
}
