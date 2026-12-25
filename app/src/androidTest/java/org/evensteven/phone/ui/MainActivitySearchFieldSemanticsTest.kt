package org.evensteven.phone.ui

import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #1190: the shared topBar search field (Recents/Contacts/Messages)
 * must carry the existing search_hint string as its screen-reader name,
 * empty and filled, while the decorative hint drawn behind the field stays
 * out of the accessibility tree so TalkBack reads the field's name once.
 *
 * Hosting choice mirrors MainActivityNavCaptureTest: [createAndroidComposeRule]
 * launches MainActivity itself and binds the Compose rule to it, so
 * onNodeWithContentDescription sees the real search row. Assumes the test
 * device/emulator locale is English (values/strings.xml: search_hint =
 * "Search contacts & numbers").
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySearchFieldSemanticsTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun emptyFieldIsNamedBySearchHintAndHintTextIsHidden() {
        awaitSearchFieldNamed()

        val field = composeRule.onNodeWithContentDescription(SEARCH_HINT)
        field.assertExists()
        assertEquals(
            "the field's contentDescription must be exactly the search_hint string",
            listOf(SEARCH_HINT),
            field.fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        )
        assertTrue(
            "the decorative hint text must not surface as its own TalkBack node",
            composeRule.onAllNodesWithText(SEARCH_HINT).fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun filledFieldKeepsTheNameAfterTyping() {
        awaitSearchFieldNamed()

        // Type through the field node found by its contentDescription; the host
        // drives searchQuery from onValueChange exactly like a real keyboard.
        composeRule.onNodeWithContentDescription(SEARCH_HINT).performTextInput("alice")
        composeRule.waitForIdle()

        val field = composeRule.onNodeWithContentDescription(SEARCH_HINT)
        field.assertExists("the field must keep its name once filled")
        assertEquals(
            "the field's contentDescription must stay exactly the search_hint string when filled",
            listOf(SEARCH_HINT),
            field.fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        )
        val typed = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("the typed text must reach the field state", "alice", typed)
        assertTrue(
            "no hint node may appear while the field holds text",
            composeRule.onAllNodesWithText(SEARCH_HINT).fetchSemanticsNodes().isEmpty()
        )
    }

    private fun awaitSearchFieldNamed() {
        composeRule.waitUntil(UI_TIMEOUT_MS) {
            composeRule.onAllNodesWithContentDescription(SEARCH_HINT).fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText(SEARCH_HINT).fetchSemanticsNodes().isEmpty()
        }
    }

    companion object {
        private const val SEARCH_HINT = "Search contacts & numbers"
        private const val UI_TIMEOUT_MS = 15_000L

        /**
         * Runs before ActivityScenarioRule launches MainActivity: wake the
         * handset and pre-grant every runtime permission the startup flow
         * (MainPermissionDecisions.startupPermissions) can request, so no
         * permission dialog covers the screen under test (MainActivityNavCaptureTest
         * pattern).
         */
        @BeforeClass
        @JvmStatic
        fun wakeAndGrantLaunchPermissions() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val automation = instrumentation.uiAutomation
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
                "android.permission.NEARBY_WIFI_DEVICES"
            )
            for (permission in permissions) {
                shellBlocking("pm grant $target $permission")
            }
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
            SystemClock.sleep(500)
        }
    }
}
