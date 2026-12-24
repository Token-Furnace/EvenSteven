package org.evensteven.phone.remote

import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.ui.MainActivity
import org.evensteven.remotecontrol.SeenNode
import org.evensteven.remotecontrol.SeenScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #489 slice B: seen-capture against the REAL [MainActivity], cross-checked
 * with a real bottom-nav tap (Steve 22:25Z rule: a real push must be visible in
 * the next capture under the same stable ref -- tap vs API, not state injection).
 *
 * Hosting choice: [createAndroidComposeRule] launches MainActivity through
 * ActivityScenarioRule and binds the Compose test rule to that activity, so
 * `onRoot(useUnmergedTree = true).fetchSemanticsNode()` is MainActivity's own
 * content root. `createComposeRule()` would launch its own empty
 * ComponentActivity host, so the capture would describe the host, not the
 * dialer. `createEmptyComposeRule()` + a manual ActivityScenario would find the
 * right root too, but nothing ties the rule to the activity lifecycle/idling,
 * so `onRoot()` can race the first composition; the Android rule waits for the
 * activity and its Compose tree. Because the rule launches the activity before
 * @Before/@Test, the wake and `pm grant` helpers run in @BeforeClass, which
 * JUnit executes before the rule -- same effect as the baseline test's
 * wake-then-grant-then-launch order.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityNavCaptureTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun navBarExportsStableRefsForMessagesAndRecents() {
        awaitNavBarReady()
        val snapshot = captureSeenSnapshot()

        val messages = snapshot.findByTestTag("nav_messages")
        assertNotNull("nav_messages must be exported in the seen tree", messages)
        assertEquals("stable ref for nav_messages is its testTag", "nav_messages", messages!!.nodeId)
        assertTrue("nav_messages must be clickable", messages.clickable)
        assertNavNodeOnScreen(messages)

        val recents = snapshot.findByTestTag("nav_recents")
        assertNotNull("nav_recents must be exported in the seen tree", recents)
        assertEquals("stable ref for nav_recents is its testTag", "nav_recents", recents!!.nodeId)
        assertTrue("nav_recents must be clickable", recents.clickable)
        assertNavNodeOnScreen(recents)

        val json = snapshot.toCanonicalJson()
        assertTrue(json.contains("\"nodeId\":\"nav_messages\""))
        assertTrue(json.contains("\"nodeId\":\"nav_recents\""))
    }

    @Test
    fun realMessagesTapFlipsSelectedInNextSeenCapture() {
        awaitNavBarReady()

        var before = captureSeenSnapshot()
        if (before.findByTestTag("nav_messages")?.selected == true) {
            // Make the upcoming tap a real flip even if a previous test left
            // the activity on Messages (rememberSaveable).
            composeRule.onNodeWithTag("nav_recents").performClick()
            composeRule.waitForIdle()
            before = captureSeenSnapshot()
        }

        val previousTag = NAV_TAGS.firstOrNull { before.findByTestTag(it)?.selected == true }
        assertNotNull("exactly one bottom-nav item must be selected before the tap", previousTag)
        assertNotEquals("nav_messages must not be selected before the tap", "nav_messages", previousTag)
        assertEquals(
            "nav_messages must be unselected before the tap",
            false,
            before.findByTestTag("nav_messages")?.selected,
        )

        // REAL tap: the semantics click action is the same handler a finger
        // triggers. Nothing writes selectedTab directly. Re-check the overlay
        // immediately before tapping so a late dialog cannot swallow the tap.
        assertNoBlockingSystemDialog()
        composeRule.onNodeWithTag("nav_messages").performClick()
        composeRule.waitForIdle()

        // API-side cross-check on the live tree...
        composeRule.onNodeWithTag("nav_messages").assertIsSelected()

        // ...and capture-side cross-check: the next seen snapshot must agree.
        val after = captureSeenSnapshot()
        val messagesAfter = after.findByTestTag("nav_messages")
        assertNotNull("nav_messages must stay exported after the tap", messagesAfter)
        assertEquals("nav_messages selected after tap", true, messagesAfter!!.selected)
        val previousAfter = after.findByTestTag(previousTag!!)
        assertNotNull("previous tab $previousTag must stay exported", previousAfter)
        assertEquals("$previousTag selected after tap", false, previousAfter!!.selected)
    }

    /**
     * Bounded wait, then an explicit overlay check: if a landing/onboarding or
     * permission surface covers MainActivity the test fails with the active
     * window package and the semantics tree instead of hanging in waitForIdle.
     */
    private fun awaitNavBarReady() {
        try {
            composeRule.waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
                composeRule.onAllNodesWithTag("nav_messages", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            fail(
                buildString {
                    append("Bottom nav did not appear within ").append(UI_TIMEOUT_MS)
                    append(" ms (").append(timeout.message).append("): a landing/onboarding/")
                    append("permission overlay is probably covering MainActivity. ")
                    append("Active window package: ").append(activeWindowPackage()).append('\n')
                    append(
                        runCatching { composeRule.onRoot(useUnmergedTree = true).printToString() }
                            .getOrElse { "semantics tree unavailable: ${it.message}" }
                    )
                }
            )
        }
        assertNoBlockingSystemDialog()
    }

    private fun captureSeenSnapshot(): SeenScreenSnapshot {
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        return SeenScreenSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            activityName = composeRule.activity.javaClass.name,
            remoteControlActive = false,
            root = root.toSeenNode(),
        )
    }

    private fun assertNavNodeOnScreen(node: SeenNode) {
        val bounds = node.bounds
        assertNotNull("${node.nodeId} must carry on-screen bounds", bounds)
        assertTrue(
            "${node.nodeId} bounds must be a non-empty on-screen rectangle: $bounds",
            bounds!!.right > bounds.left && bounds.bottom > bounds.top,
        )
    }

    private fun activeWindowPackage(): String? =
        InstrumentationRegistry.getInstrumentation()
            .uiAutomation.rootInActiveWindow?.packageName?.toString()

    private fun assertNoBlockingSystemDialog() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val deadline = SystemClock.uptimeMillis() + OVERLAY_GRACE_MS
        var pkg = activeWindowPackage()
        // Null (transient no-window) keeps polling: only the target window passes.
        while (pkg != target && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(100)
            pkg = activeWindowPackage()
        }
        assertTrue(
            "A system overlay is on top of MainActivity (active window package=$pkg, " +
                "expected $target). Dismiss keyguard/permission dialogs; the test " +
                "refuses to tap through an overlay.",
            pkg == target,
        )
    }

    companion object {
        private val NAV_TAGS =
            listOf("nav_favorites", "nav_recents", "nav_contacts", "nav_messages")
        private const val UI_TIMEOUT_MS = 15_000L
        private const val OVERLAY_GRACE_MS = 5_000L

        /**
         * Runs before ActivityScenarioRule launches MainActivity: wake the
         * handset and pre-grant every runtime permission the startup flow
         * (MainPermissionDecisions.startupPermissions) can request, so no
         * permission dialog covers the screen under test. Package name comes
         * from the instrumentation target so the smsRoleProof flavor works.
         */
        @BeforeClass
        @JvmStatic
        fun wakeAndGrantLaunchPermissions() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val automation = instrumentation.uiAutomation
            // executeShellCommand().close() does NOT wait for completion
            // (checker HIGH finding): drain output to EOF so wake/dismiss/
            // grants actually finish before the rule launches MainActivity.
            fun shellBlocking(command: String) {
                automation.executeShellCommand(command).use { pfd ->
                    java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
                }
            }
            shellBlocking("input keyevent KEYCODE_WAKEUP")
            shellBlocking("wm dismiss-keyguard")
            Thread.sleep(500)
            val context = instrumentation.targetContext
            val target = context.packageName
            val permissions = listOf(
                "android.permission.RECORD_AUDIO",
                "android.permission.READ_CONTACTS",
                "android.permission.READ_PHONE_STATE",
                "android.permission.CALL_PHONE",
                "android.permission.ANSWER_PHONE_CALLS",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.BLUETOOTH_SCAN",
                "android.permission.BLUETOOTH_CONNECT",
                "android.permission.NEARBY_WIFI_DEVICES",
            )
            for (permission in permissions) {
                shellBlocking("pm grant $target $permission")
            }
            // Fail loudly if a startup permission from MainPermissionDecisions
            // is still missing (undeclared on this API level, grant raced, ...).
            // #1105: RECORD_AUDIO is no longer a startup permission.
            val startup = buildList {
                add("android.permission.READ_CONTACTS")
                add("android.permission.READ_PHONE_STATE")
                add("android.permission.CALL_PHONE")
                add("android.permission.ANSWER_PHONE_CALLS")
                if (Build.VERSION.SDK_INT >= 33) add("android.permission.POST_NOTIFICATIONS")
                if (Build.VERSION.SDK_INT >= 31) add("android.permission.BLUETOOTH_CONNECT")
            }
            val missing = startup.filter {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            check(missing.isEmpty()) {
                "Startup permissions still not granted after pm grant: $missing"
            }
        }
    }
}
