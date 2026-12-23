package org.evensteven.phone.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.sip.CauseChain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** #833: on the real main screen, a failure message stays until the user closes it. Places no call. */
@RunWith(AndroidJUnit4::class)
class CallFailureStaysUntilClosedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val coordinator get() = EvenStevenApp.instance.callCoordinator

    @After
    fun clearFailure() = coordinator.consumeLastCallFailure()

    @Test
    fun laterNormalAndMissedCallsLeaveTheFailureOpen() {
        coordinator.reportCallFailure(CauseChain(telecomCode = 3, sipStatus = 486, neverConnected = true))
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(CLOSE).fetchSemanticsNodes().isNotEmpty()
        }

        // DisconnectCause.REMOTE after answer, then DisconnectCause.MISSED.
        coordinator.reportCallFailure(CauseChain(telecomCode = 3))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CLOSE).assertIsDisplayed()
        coordinator.reportCallFailure(CauseChain(telecomCode = 5, isIncoming = true, neverConnected = true))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CLOSE).assertIsDisplayed()
        assertEquals(486, coordinator.lastCallFailure.value?.sipStatus)

        composeRule.onNodeWithTag(CLOSE).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CLOSE).assertDoesNotExist()
        assertNull(coordinator.lastCallFailure.value)
    }

    companion object {
        private const val CLOSE = "call_failure_close"

        /** The rule launches the activity before @Before, so a dark screen is woken here. */
        @BeforeClass
        @JvmStatic
        fun wakeScreen() {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard").forEach { command ->
                automation.executeShellCommand(command).use { pfd ->
                    java.io.FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
                }
            }
        }
    }
}
