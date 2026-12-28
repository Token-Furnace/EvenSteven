package org.evensteven.phone.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.FailedCallTarget
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private val ringing = mutableListOf<String>()

    @After
    fun clearFailure() {
        ringing.forEach { onMain { coordinator.onCallEnded(it, "Call ended") } }
        coordinator.consumeLastCallFailure()
    }

    @Test
    fun callAgainBelongsToTheNewestFailureOnly() {
        val target = FailedCallTarget("5550100", CallLineId.Sip("no-such-line"), "", withVideo = false)
        val first = CauseChain(telecomCode = 3, sipStatus = 503, neverConnected = true)
        coordinator.reportCallFailure(first, target)
        assertEquals(target, coordinator.callAgainTarget(first))
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(CALL_AGAIN).fetchSemanticsNodes().isNotEmpty()
        }

        // A later normal end changes nothing; a later failure without a target has no button.
        coordinator.reportCallFailure(CauseChain(telecomCode = 3))
        assertEquals(target, coordinator.callAgainTarget(first))
        val second = CauseChain(telecomCode = 3, sipStatus = 480, neverConnected = true)
        coordinator.reportCallFailure(second)
        assertNull(coordinator.callAgainTarget(first))
        assertNull(coordinator.callAgainTarget(second))

        // Busy: the target is known, but trying again right away is pointless.
        val busy = CauseChain(telecomCode = 3, sipStatus = 486, neverConnected = true)
        coordinator.reportCallFailure(busy, target)
        assertNull(coordinator.callAgainTarget(busy))
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(CALL_AGAIN).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag(CLOSE).assertIsDisplayed()
    }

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

    /** The message is open on the main screen when a call comes in. */
    @Test
    fun incomingCallIsNotCoveredAndTheFailureComesBackAfterIt() {
        coordinator.reportCallFailure(BUSY)
        waitFor(CLOSE)

        ring("833-over-main")
        waitFor(ANSWER)
        assertOnlyTheCallShows()

        onMain { coordinator.onCallConnected("833-over-main", "opus") }
        waitFor(BANNER)
        composeRule.onNodeWithTag(CLOSE).assertDoesNotExist()
        composeRule.onNodeWithTag(HANGUP).assertIsDisplayed()
        // The topmost button of the call screen lies below the banner, not under it.
        val banner = composeRule.onNodeWithTag(BANNER).fetchSemanticsNode().boundsInRoot
        val topButton = composeRule.onNodeWithTag("incall_stats_button").fetchSemanticsNode().boundsInRoot
        assertTrue("banner $banner covers $topButton", banner.bottom <= topButton.top)
        val fullHeight = hangupHeight()

        // The keypad needs the height: the banner gives way, End call keeps its size.
        composeRule.onNodeWithTag("incall_keypad").performClick()
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag(BANNER).fetchSemanticsNodes().isEmpty() }
        assertEquals(fullHeight, hangupHeight(), 1f)
        composeRule.onNodeWithTag(CLOSE).assertDoesNotExist()

        onMain { coordinator.onCallEnded("833-over-main", "Call ended") }
        waitFor(CLOSE)
        assertEquals(486, coordinator.lastCallFailure.value?.sipStatus)
    }

    /** The failure arrives while the incoming-call screen is already up. */
    @Test
    fun failureDuringRingingWaitsAndCanBeClosedInTheCall() {
        ring("833-in-call")
        waitFor(ANSWER)
        coordinator.reportCallFailure(BUSY)
        composeRule.waitForIdle()
        assertOnlyTheCallShows()

        onMain { coordinator.onCallConnected("833-in-call", "opus") }
        waitFor(BANNER)
        composeRule.onNodeWithTag("in_call_failure_close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(BANNER).assertDoesNotExist()
        composeRule.onNodeWithTag(HANGUP).assertIsDisplayed()
        assertNull(coordinator.lastCallFailure.value)
    }

    /**
     * A held call and the encryption check fill the screen. Shown or held back, the failure
     * takes nothing from End call. Holds on any screen and font size (`wm size`, `wm density`,
     * font_scale).
     */
    @Test
    fun endCallKeepsItsSizeHoweverFullTheCallScreenIs() {
        ring("833-full")
        waitFor(ANSWER)
        onMain { coordinator.onCallConnected("833-full", "opus") }
        waitFor(HANGUP)
        assertFailureTakesNothingFromEndCall("one call")

        holdASecondCall()
        waitFor("incall_secondary_banner")
        assertFailureTakesNothingFromEndCall("and a held call")

        onMain { coordinator.onCallEncryptionChanged("833-full", SipMediaEncryption.ZRTP, false, "ab12") }
        waitFor("incall_zrtp_banner")
        assertFailureTakesNothingFromEndCall("and an unchecked ZRTP code")
    }

    private fun assertFailureTakesNothingFromEndCall(state: String) {
        coordinator.reportCallFailure(BUSY)
        composeRule.waitForIdle()
        val shown = bannerShows()
        val with = hangupHeight()
        onMain { coordinator.consumeLastCallFailure() }
        composeRule.waitForIdle()
        val without = hangupHeight()
        android.util.Log.i("Failure833", "$state: banner=$shown with=$with without=$without")
        assertEquals(state, without, with, 1f)
    }

    /** A second call exists only after dialling one, so this test puts a copy of the first in its place. */
    @Suppress("UNCHECKED_CAST")
    private fun holdASecondCall() = onMain {
        fun leg(name: String) = coordinator.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(coordinator) as MutableStateFlow<UnifiedCallInfo?>
        ringing += "833-held"
        leg("_sipSecondaryLeg").value =
            leg("_sipActiveCall").value!!.copy(callId = "833-held", phase = CallPhase.ON_HOLD)
    }

    private fun bannerShows() = composeRule.onAllNodesWithTag(BANNER).fetchSemanticsNodes().isNotEmpty()

    private fun hangupHeight() = composeRule.onNodeWithTag(HANGUP).fetchSemanticsNode().boundsInRoot.height

    private fun assertOnlyTheCallShows() {
        composeRule.onNodeWithTag(CLOSE).assertDoesNotExist()
        composeRule.onNodeWithTag(BANNER).assertDoesNotExist()
        composeRule.onNodeWithTag(ANSWER).assertIsDisplayed()
        composeRule.onNodeWithTag("incall_decline_button").assertIsDisplayed()
    }

    /** What the SIP engine reports for an INVITE; no line and no network is used. */
    private fun ring(callKey: String) {
        ringing += callKey
        onMain {
            coordinator.onIncomingCall(
                callKey = callKey,
                accountId = "833-test-line",
                number = "5550100",
                name = "Lab caller",
                hasVideoOffer = false,
                hasDisplayName = true,
                accountSnapshot = IncomingAccountSnapshot(
                    lineLabel = "Lab",
                    transportLabel = "TLS",
                    mediaEncryption = SipMediaEncryption.NONE,
                    enabledAtPin = true,
                    audioOnlyProvider = false,
                ),
            )
        }
    }

    private fun waitFor(tag: String) = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun onMain(action: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(action)

    companion object {
        private val BUSY = CauseChain(telecomCode = 3, sipStatus = 486, neverConnected = true)
        private const val ANSWER = "incall_answer_button"
        private const val HANGUP = "incall_hangup_button"
        private const val BANNER = "in_call_failure_banner"
        private const val CLOSE = "call_failure_close"
        private const val CALL_AGAIN = "call_failure_call_again"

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
