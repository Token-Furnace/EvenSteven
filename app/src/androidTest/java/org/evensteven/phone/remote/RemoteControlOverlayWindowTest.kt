package org.evensteven.phone.remote

import android.os.Build
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.remotecontrol.RemoteControlActionKind
import org.evensteven.remotecontrol.RemoteControlActionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins the popup/sheet fix (S20 smoke): a ModalBottomSheet lives in its own
 * window, so seen capture must enumerate it, tap dispatch must reach it, and
 * BACK must go through its OnBackPressedDispatcher instead of a synthetic
 * KeyEvent on the activity's Compose view.
 */
class RemoteControlOverlayWindowTest {

    @get:Rule
    val composeRule = createComposeRule()

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun sheetWindowIsSeenDispatchedToAndDismissedByBack() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val sheetVisible = mutableStateOf(false)
        val sheetComposed = AtomicBoolean(false)
        val dismissRequests = AtomicInteger(0)
        var sheetClicks = 0
        lateinit var hostView: View
        composeRule.setContent {
            hostView = LocalView.current
            Column {
                Button(
                    onClick = { sheetVisible.value = true },
                    modifier = Modifier.testTag("open_sheet"),
                ) { Text("Open sheet") }
            }
            if (sheetVisible.value) {
                ModalBottomSheet(onDismissRequest = {
                    dismissRequests.incrementAndGet()
                    sheetVisible.value = false
                }) {
                    SideEffect { sheetComposed.set(true) }
                    Button(
                        onClick = { sheetClicks++ },
                        modifier = Modifier.testTag("sheet_action"),
                    ) { Text("Sheet action") }
                }
            }
        }
        composeRule.onNodeWithTag("open_sheet").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { sheetComposed.get() }
        composeRule.waitForIdle()

        val registration = RemoteControlRegistry.register(probeHost(hostView))
        try {
            // (a) seen capture enumerates the sheet's own window. Poll:
            // the sheet window finishes attaching/animating after
            // composition, and capture must wait for it to be visible.
            var snapshot: org.evensteven.remotecontrol.SeenScreenSnapshot? = null
            composeRule.waitUntil(timeoutMillis = 5_000) {
                snapshot = RemoteControlRegistry.captureSeenOnMain()
                snapshot?.findByTestTag("sheet_action") != null
            }
            assertNotNull("seen snapshot captured", snapshot)
            assertNotNull(
                "sheet content is part of seen",
                snapshot?.findByTestTag("sheet_action"),
            )
            assertTrue(
                "overlay nodes carry the window ref prefix",
                snapshot?.root?.children?.any { it.nodeId.startsWith("window[") } == true,
            )

            // (b) tap dispatch reaches the sheet root.
            assertEquals(
                RemoteControlExecution.TapPerformed("sheet_action"),
                RemoteControlRegistry.executeOnMain(
                    RemoteControlActionRequest(
                        RemoteControlActionKind.TAP,
                        targetId = "sheet_action",
                    ),
                ),
            )
            composeRule.waitForIdle()
            assertEquals(1, sheetClicks)

            // (c) BACK reaches the sheet dialog's OnBackPressedDispatcher.
            assertEquals(
                RemoteControlExecution.KeyPerformed("back"),
                RemoteControlRegistry.executeOnMain(
                    RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "back"),
                ),
            )
            composeRule.waitUntil(timeoutMillis = 5_000) { dismissRequests.get() > 0 }
            assertTrue(dismissRequests.get() > 0)
        } finally {
            registration.close()
        }
    }
}

private fun probeHost(view: View) = RemoteControlHost(
    activityName = "OverlayProbeActivity",
    activeTab = { null },
    openDialogs = { emptyList() },
    semanticsRoot = { semanticsRootOf(view) },
    keyView = { view },
)

/**
 * Mirrors RemoteControlRegistry's private reflection helper: the host root is
 * read from the activity Compose view, not composeRule.onRoot(), because with
 * a sheet open there is more than one Compose root.
 */
private fun semanticsRootOf(view: View): SemanticsNode? = runCatching {
    val method = view.javaClass.methods.firstOrNull { it.name == "getSemanticsOwner" }
        ?: return@runCatching null
    (method.invoke(view) as? SemanticsOwner)?.unmergedRootSemanticsNode
}.getOrNull()
