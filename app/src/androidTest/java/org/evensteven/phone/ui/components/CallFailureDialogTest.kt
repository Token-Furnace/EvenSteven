package org.evensteven.phone.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.R
import org.evensteven.phone.calls.FailureBlame
import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.calls.RetryAdvice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #833 slice b-fix3: Compose UI tests for [CallFailureDialog] per the Shri
 * recorded dispositions (board a0f3468f): main line = reason text EXACTLY as
 * reported; small line under = the code; Close only - NO Retry button on the
 * first fix ("Call again" is a later step, pending Shri ruling); b-fix3 s20
 * retest defect 3: the message STAYS until the user closes it - every
 * auto-dismiss path killed, no timer (Close/back invoke onDismiss only,
 * never auto-redial); tappable while shown.
 *
 * Control-evidence spot-check expectations folded (stay validation-only, no
 * live calls): decline 603 / unavailable 480 remote class neutral title never
 * local strict-routing wording and never duplicating the main line (#816
 * b-fix3) with Close tappable; local-hangup LOCAL stays silent at the wiring
 * side (verdict routing, not this composable).
 */
@RunWith(AndroidJUnit4::class)
class CallFailureDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: android.content.Context
        get() = ApplicationProvider.getApplicationContext()

    private fun str(res: Int): String = context.getString(res)

    private fun setDialog(
        verdict: FailureVerdict,
        onDismiss: () -> Unit = {},
        onCallAgain: (() -> Unit)? = null,
    ) {
        composeRule.setContent {
            MaterialTheme {
                Surface {
                    CallFailureDialog(
                        verdict = verdict,
                        onDismiss = onDismiss,
                        onCallAgain = onCallAgain,
                    )
                }
            }
        }
    }

    private fun failure(
        message: String = "Call could not be completed.",
        code: String = "",
        blame: FailureBlame = FailureBlame.none,
    ) = FailureVerdict(
        plainMessage = message,
        exactCode = code,
        retryAdvice = RetryAdvice.doNotRetry,
        blame = blame,
        rawChainEcho = "",
    )

    private fun nodeCount(text: String): Int =
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes().size

    // ---- dialog strings: title per blame, body main line, code small line, close always ----

    @Test
    fun title_farEnd_reasonIsTheTitle_shownOnce() {
        val msg = "603 Decline"
        setDialog(failure(message = msg, blame = FailureBlame.farEnd))
        composeRule.onNodeWithText(msg).assertIsDisplayed()
        assertEquals("title must not duplicate the main line", 1, nodeCount(msg))
    }

    @Test
    fun title_network_reasonIsTheTitle_shownOnce() {
        val msg = "Service Unavailable"
        setDialog(failure(message = msg, blame = FailureBlame.network))
        composeRule.onNodeWithText(msg).assertIsDisplayed()
        assertEquals("title must not duplicate the main line", 1, nodeCount(msg))
    }

    @Test
    fun body_mainLine_reasonExactlyAsReported_isShown() {
        val msg = "Line busy."
        setDialog(failure(message = msg))
        composeRule.onNodeWithText(msg).assertIsDisplayed()
    }

    @Test
    fun exactCode_smallLine_shownWhenNonBlank() {
        val code = "SIP 486"
        setDialog(failure(code = code))
        composeRule.onNodeWithText(code).assertIsDisplayed()
    }

    @Test
    fun exactCode_absentWhenBlank() {
        setDialog(failure(code = ""))
        assertEquals("no code line when blank", 0, nodeCount("SIP 486"))
    }

    @Test
    fun closeButton_existsAlways() {
        setDialog(failure())
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
    }

    @Test
    fun retryButton_absent_ShriNoRetryFirstFix() {
        setDialog(failure())
        assertEquals("NO Retry button on the first fix (Shri recorded)", 0, nodeCount(str(R.string.retry_button)))
    }

    @Test
    fun callAgain_absentUnlessOffered() {
        setDialog(failure())
        assertEquals(0, nodeCount(str(R.string.call_again)))
    }

    @Test
    fun callAgain_callsOnlyWhenTapped_andCloseNeverCalls() {
        var calls = 0
        var dismisses = 0
        setDialog(failure(), onDismiss = { dismisses++ }, onCallAgain = { calls++ })
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("close never calls", 0, calls)
        assertEquals(1, dismisses)
        composeRule.onNodeWithText(str(R.string.call_again)).performClick()
        composeRule.waitForIdle()
        assertEquals("one tap, one call", 1, calls)
        assertEquals(1, dismisses)
    }

    @Test
    fun moreInfo_showsWhatNetworkAndAndroidSaid_afterOneTap() {
        val network = context.getString(R.string.call_failure_network_said, "Not Found")
        val android = context.getString(R.string.call_failure_android_said, "Number not valid")
        setDialog(failure("Call not connected", "Not Found · SIP 404")
            .copy(networkSaid = "Not Found", androidSaid = "Number not valid", details = listOf("Line: Office")))
        assertEquals(0, nodeCount(android))
        composeRule.onNodeWithText(str(R.string.call_failure_more_info)).performClick()
        composeRule.onNodeWithText(network).assertIsDisplayed()
        composeRule.onNodeWithText(android).assertIsDisplayed()
        composeRule.onNodeWithText("Line: Office").assertIsDisplayed()
        assertEquals(0, nodeCount(str(R.string.call_failure_more_info)))
    }

    @Test
    fun moreInfo_reachableWhenExactCodeBlank_butReceivedTextLeftOut() {
        // #833 audit: blank exactCode must not hide More info when received
        // text is not in the two lines.
        val network = context.getString(R.string.call_failure_network_said, "Carrier refused this call")
        setDialog(
            failure("Call not connected", "")
                .copy(networkSaid = "Carrier refused this call")
        )
        composeRule.onNodeWithText(str(R.string.call_failure_more_info)).assertIsDisplayed()
        composeRule.onNodeWithText(str(R.string.call_failure_more_info)).performClick()
        composeRule.onNodeWithText(network).assertIsDisplayed()
    }

    @Test
    fun moreInfo_absentWhenNothingIsLeftOut() {
        setDialog(failure("Busy Here", "SIP 486").copy(serverSaid = "Busy Here"))
        assertEquals(0, nodeCount(str(R.string.call_failure_more_info)))
    }

    // ---- b-fix3 red-on-old-code behavioural pins ----

    @Test
    fun redOnOldCode_486busy_reasonMainCodeOnceTitleNoDuplicate() {
        val msg = "Busy Here"
        val code = "SIP 486"
        setDialog(failure(message = msg, code = code, blame = FailureBlame.farEnd))
        composeRule.onNodeWithText(msg).assertIsDisplayed()
        assertEquals("code must appear exactly once", 1, nodeCount(code))
        assertEquals("reason must not duplicate into title", 1, nodeCount(msg))
    }

    @Test
    fun redOnOldCode_noAutoClose_staysUntilUserCloses() {
        var dismisses = 0
        setDialog(
            verdict = failure(),
            onDismiss = { dismisses++ },
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
        assertEquals("must stay until user closes (no auto-dismiss)", 0, dismisses)
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("close dismisses once", 1, dismisses)
    }

    // ---- dismiss semantics ----

    @Test
    fun close_click_invokesOnDismissOnce_noAutoRedial() {
        var dismisses = 0
        setDialog(
            verdict = failure(),
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("close must dismiss once", 1, dismisses)
    }

    @Test
    fun backDismiss_onDismissRequest_only_noAutoRedial() {
        var dismisses = 0
        setDialog(
            verdict = failure(),
            onDismiss = { dismisses++ },
        )
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .uiAutomation.executeShellCommand("input keyevent 4")
        composeRule.waitForIdle()
        composeRule.waitForIdle()
        assertEquals("back must dismiss once", 1, dismisses)
    }

    @Test
    fun closeTappableWhileShown() {
        var dismisses = 0
        setDialog(
            verdict = failure(),
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("close must dismiss", 1, dismisses)
    }
}
