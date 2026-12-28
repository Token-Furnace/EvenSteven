package org.evensteven.phone.remote

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getScrollViewportLength
import androidx.compose.ui.semantics.pageDown
import androidx.compose.ui.semantics.pageLeft
import androidx.compose.ui.semantics.pageRight
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import org.evensteven.remotecontrol.RemoteControlActionKind
import org.evensteven.remotecontrol.RemoteControlActionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #489 W3 dispatch proof: the semantics executor invokes the SAME
 * OnClick/SetText actions a finger triggers (counters/state change
 * through the real handlers), and the registry executes a planned TAP
 * end-to-end. Emulator execution is the VM136 leg (same owed leg as
 * [SeenSemanticsCaptureTest]); this compiles into assembleDebugAndroidTest.
 */
class RemoteControlActionDispatchTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun tapInvokesRealClickHandlerAndSetTextEditsRealField() {
        var clicks = 0
        var fieldText = ""
        composeRule.setContent {
            Column {
                Button(
                    onClick = { clicks++ },
                    modifier = Modifier.testTag("probe_button"),
                ) {
                    Text("Probe")
                }
                OutlinedTextField(
                    value = fieldText,
                    onValueChange = { fieldText = it },
                    modifier = Modifier.testTag("probe_field"),
                )
            }
        }
        composeRule.waitForIdle()
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()

        assertEquals(
            RemoteControlSemanticsExecutor.TapOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchTap(root, "probe_button"),
        )
        assertEquals(1, clicks)

        assertEquals(
            RemoteControlSemanticsExecutor.TextOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSetText(root, "probe_field", "9025550100"),
        )
        composeRule.waitForIdle()
        assertEquals("9025550100", fieldText)
        composeRule.onNodeWithTag("probe_field").assertTextEquals("9025550100")

        assertEquals(
            RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND,
            RemoteControlSemanticsExecutor.dispatchTap(root, "probe_missing"),
        )
    }

    @Test
    fun tapTogglesRealSwitchThroughSemantics() {
        var checked = true
        composeRule.setContent {
            Switch(
                checked = checked,
                onCheckedChange = { checked = it },
                modifier = Modifier.testTag("probe_switch"),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("probe_switch").assertIsOn()

        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(
            RemoteControlSemanticsExecutor.TapOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchTap(root, "probe_switch"),
        )
        composeRule.waitForIdle()
        assertEquals(false, checked)
        composeRule.onNodeWithTag("probe_switch").assertIsOff()
    }

    @Test
    fun registryCaptureAndExecuteTapEndToEnd() {
        var clicks = 0
        var remoteDuringClick: Boolean? = null
        composeRule.setContent {
            Button(
                onClick = {
                    clicks++
                    // SAFETY GATE layer 2: API dispatch must be marked
                    // remote-originated for the click duration (PR #539
                    // placeCall second layer reads this marker).
                    remoteDuringClick = RemoteControlDispatchContext.isRemoteDispatch()
                },
                modifier = Modifier.testTag("probe_registry_button"),
            ) {
                Text("Registry probe")
            }
        }
        composeRule.waitForIdle()
        val registration = RemoteControlRegistry.register(
            RemoteControlHost(
                activityName = "ProbeActivity",
                activeTab = { "probe" },
                openDialogs = { emptyList() },
                semanticsRoot = {
                    composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
                },
                keyView = { null },
            ),
        )
        try {
            val snapshot = RemoteControlRegistry.captureSeenOnMain()
            assertNotNull("registry captures a seen snapshot", snapshot)
            assertNotNull(snapshot?.findByTestTag("probe_registry_button"))

            val execution = RemoteControlRegistry.executeOnMain(
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "probe_registry_button",
                ),
            )
            assertEquals(
                RemoteControlExecution.TapPerformed("probe_registry_button"),
                execution,
            )
            assertEquals(1, clicks)
            assertEquals(true, remoteDuringClick)
            assertEquals(
                false,
                RemoteControlDispatchContext.isRemoteDispatch(),
            )
        } finally {
            registration.close()
        }
    }

    @Test
    fun swipeInvokesPageDownActionAndRefusesWithoutScrollActions() {
        var pageClicks = 0
        var pageHandled = true
        composeRule.setContent {
            Column {
                Box(
                    Modifier
                        .testTag("probe_page")
                        .semantics { pageDown { pageClicks++; pageHandled } },
                )
                Text("plain", Modifier.testTag("probe_plain"))
            }
        }
        composeRule.waitForIdle()
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()

        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_page", "up"),
        )
        assertEquals(1, pageClicks)

        // False-returning page action -> ACTION_RETURNED_FALSE refusal.
        pageHandled = false
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.ACTION_RETURNED_FALSE,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_page", "up"),
        )

        // Node without PageUp/ScrollBy: down refuses NOT_SCROLLABLE.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.NOT_SCROLLABLE,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_page", "down"),
        )
        // Node without any scroll action refuses.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.NOT_SCROLLABLE,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_plain", "up"),
        )
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.NOT_FOUND,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_missing", "up"),
        )
    }

    @Test
    fun swipeScrollByFallbackCapturesPageSizedDeltas() {
        var captured: Pair<Float, Float>? = null
        var viewport: Float? = null
        composeRule.setContent {
            Box(
                Modifier
                    .testTag("probe_scroll")
                    .semantics {
                        scrollBy { x, y ->
                            captured = x to y
                            true
                        }
                        getScrollViewportLength { viewport }
                    },
            )
        }
        composeRule.waitForIdle()
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()

        // No viewport length exposed yet -> best-effort fallback page.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_scroll", "down"),
        )
        assertEquals(0f to -500f, captured)

        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_scroll", "left"),
        )
        assertEquals(500f to 0f, captured)

        // Viewport-sized page when the node exposes it.
        viewport = 720f
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_scroll", "up"),
        )
        assertEquals(0f to 720f, captured)
    }

    @Test
    fun swipeScrollsLazyColumnBelowFoldHeadlessly() {
        // Direct construction: rememberLazyListState() is @Composable and
        // cannot be called from the test body (compile error caught by CI).
        val listState = LazyListState()
        composeRule.setContent {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .testTag("probe_list")
                    .fillMaxSize(),
            ) {
                items(60) { index -> Text("item $index") }
            }
        }
        composeRule.waitForIdle()
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()

        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_list", "up"),
        )
        // ScrollBy pages asynchronously; wait for the content to move.
        var scrolled = false
        repeat(50) {
            composeRule.waitForIdle()
            if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
                scrolled = true
                return@repeat
            }
        }
        assertTrue("lazy column did not scroll on swipe up", scrolled)
    }

    @Test
    fun registryExecutesSwipePlanEndToEnd() {
        var pageClicks = 0
        composeRule.setContent {
            Box(
                Modifier
                    .testTag("probe_registry_page")
                    .semantics { pageDown { pageClicks++; true } },
            )
        }
        composeRule.waitForIdle()
        val registration = RemoteControlRegistry.register(
            RemoteControlHost(
                activityName = "ProbeActivity",
                activeTab = { "probe" },
                openDialogs = { emptyList() },
                semanticsRoot = {
                    composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
                },
                keyView = { null },
            ),
        )
        try {
            val execution = RemoteControlRegistry.executeOnMain(
                RemoteControlActionRequest(
                    RemoteControlActionKind.SWIPE,
                    targetId = "probe_registry_page",
                    text = "probe_to_ref",
                    key = "up",
                ),
            )
            assertEquals(
                RemoteControlExecution.SwipePerformed("probe_registry_page", "up"),
                execution,
            )
            assertEquals(1, pageClicks)
        } finally {
            registration.close()
        }
    }

    @Test
    fun swipeHorizontalPageLeftRightPrimaryWithScrollByFallback() {
        var pageRightClicks = 0
        var pageLeftClicks = 0
        var pageHandled = true
        var captured: Pair<Float, Float>? = null
        composeRule.setContent {
            Column {
                Box(
                    Modifier
                        .testTag("probe_hpage")
                        .semantics {
                            pageRight { pageRightClicks++; pageHandled }
                            pageLeft { pageLeftClicks++; pageHandled }
                            scrollBy { x, y ->
                                captured = x to y
                                true
                            }
                        },
                )
                Box(
                    Modifier
                        .testTag("probe_hscroll")
                        .semantics { scrollBy { x, y -> captured = x to y; true } },
                )
                Text("plain", Modifier.testTag("probe_hplain"))
            }
        }
        composeRule.waitForIdle()
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()

        // finger left -> content forward -> PageRight primary, ScrollBy untouched.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_hpage", "left"),
        )
        assertEquals(1, pageRightClicks)
        assertEquals(0, pageLeftClicks)
        assertTrue("ScrollBy consulted while PageRight present", captured == null)

        // finger right -> content backward -> PageLeft primary.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_hpage", "right"),
        )
        assertEquals(1, pageRightClicks)
        assertEquals(1, pageLeftClicks)
        assertTrue("ScrollBy consulted while PageLeft present", captured == null)

        // False-returning page action -> ACTION_RETURNED_FALSE refusal, no fallback.
        pageHandled = false
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.ACTION_RETURNED_FALSE,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_hpage", "left"),
        )
        assertEquals(2, pageRightClicks)
        assertTrue("ScrollBy consulted on refusal", captured == null)

        // Absent page actions fall back to ScrollBy capture, signs unchanged.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_hscroll", "left"),
        )
        assertEquals(500f to 0f, captured)
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_hscroll", "right"),
        )
        assertEquals(-500f to 0f, captured)

        // Node without any scroll action refuses horizontally.
        assertEquals(
            RemoteControlSemanticsExecutor.SwipeOutcome.NOT_SCROLLABLE,
            RemoteControlSemanticsExecutor.dispatchSwipe(root, "probe_hplain", "left"),
        )
    }
}
