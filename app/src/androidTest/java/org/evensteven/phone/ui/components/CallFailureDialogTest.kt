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
 * #833 slice b job D (adapted to the landed contract + Steve+Shri layout):
 * Compose UI tests for [CallFailureDialog]. Agreed layout: main line = reason
 * text EXACTLY as reported; small line under = the code; Retry neutral copy
 * where retryAdvice retryNow/retry-later, close otherwise; b-fix3 s20 retest
 * defect 3: the message STAYS until the user closes it - every auto-dismiss
 * path killed, no timer (Close/back invoke onDismiss only, never onRetry);
 * tappable while shown; NEVER auto-redial (Close/back invoke onDismiss only,
 * never onRetry).
 *
 * Control-evidence spot-check expectations folded (stay validation-only, no
 * live calls): busy-class verdict (retry-later far-end) gets the dialog same
 * treatment incl. Retry; decline 603 / unavailable 480 remote class neutral
 * title never local strict-routing wording and never duplicating the main line
 * (#816 b-fix3) with Close tappable; local-hangup LOCAL stays silent at the
 * wiring side (verdict routing, not this composable).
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
        onRetry: () -> Unit = {},
        onDismiss: () -> Unit = {},
    ) {
        composeRule.setContent {
            MaterialTheme {
                Surface {
                    CallFailureDialog(
                        verdict = verdict,
                        onRetry = onRetry,
                        onDismiss = onDismiss,
                    )
                }
            }
        }
    }

    private fun failure(
        message: String = "Call could not be completed.",
        code: String = "",
        retry: RetryAdvice = RetryAdvice.doNotRetry,
        blame: FailureBlame = FailureBlame.none,
    ) = FailureVerdict(
        plainMessage = message,
        exactCode = code,
        retryAdvice = retry,
        blame = blame,
        rawChainEcho = "",
    )

    private fun nodeCount(text: String): Int =
        composeRule.onAllNodesWithText(text).fetchSemanticsNodes().size

    // ---- dialog strings: title per blame, body main line, code small line, close always ----

    @Test
    fun title_farEnd_neutralTitle_neverLocalWording_noMainDuplicate() {
        val msg = "603 Decline"
        setDialog(failure(message = msg, blame = FailureBlame.farEnd))
        composeRule.onNodeWithText(msg).assertIsDisplayed()
        // remote class must never show the local strict-routing wording as headline
        assertEquals(0, nodeCount(str(R.string.route_error_title)))
        // b-fix3 s20 retest defect 1: blame-driven title must NOT duplicate main
        assertEquals("title must not duplicate the main line", 1, nodeCount(msg))
        composeRule.onNodeWithText(str(R.string.call_fail_title_failed)).assertIsDisplayed()
    }

    @Test
    fun title_network_neutralTitle_neverLocalWording_noMainDuplicate() {
        val msg = "Service Unavailable"
        setDialog(failure(message = msg, blame = FailureBlame.network))
        composeRule.onNodeWithText(msg).assertIsDisplayed()
        assertEquals(0, nodeCount(str(R.string.route_error_title)))
        assertEquals("title must not duplicate the main line", 1, nodeCount(msg))
        composeRule.onNodeWithText(str(R.string.call_fail_title_failed)).assertIsDisplayed()
    }

    @Test
    fun title_phone_keepsStrictRoutingWording() {
        setDialog(failure(blame = FailureBlame.phone))
        composeRule.onNodeWithText(str(R.string.route_error_title)).assertIsDisplayed()
    }

    @Test
    fun title_app_keepsStrictRoutingWording() {
        setDialog(failure(blame = FailureBlame.app))
        composeRule.onNodeWithText(str(R.string.route_error_title)).assertIsDisplayed()
    }

    @Test
    fun title_none_fallsBackToNeutralTitle() {
        setDialog(failure(blame = FailureBlame.none))
        composeRule.onNodeWithText(str(R.string.call_fail_title_failed)).assertIsDisplayed()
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
        setDialog(failure(retry = RetryAdvice.doNotRetry))
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
    }

    // ---- Retry gating (canRetry pattern: definitive retryable advice only) ----

    @Test
    fun retryPresent_whenRetryNow() {
        setDialog(failure(retry = RetryAdvice.retryNow))
        composeRule.onNodeWithText(str(R.string.retry_button)).assertIsDisplayed()
    }

    @Test
    fun retryPresent_whenRetryLater_busyClassSameTreatment() {
        // #815 control fold: busy-class verdict (retry-later) gets the dialog
        // same treatment as every failure, Retry offered where advice allows.
        setDialog(failure(retry = RetryAdvice.retryLater, blame = FailureBlame.farEnd))
        composeRule.onNodeWithText(str(R.string.retry_button)).assertIsDisplayed()
    }

    @Test
    fun retryAbsent_whenDoNotRetry_declineClassCloseOnly() {
        setDialog(failure(retry = RetryAdvice.doNotRetry, blame = FailureBlame.farEnd))
        assertEquals("Retry must be absent for doNotRetry", 0, nodeCount(str(R.string.retry_button)))
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
    }

    @Test
    fun retryAbsent_whenUnknown_neverExposesUncertainRetry() {
        setDialog(failure(retry = RetryAdvice.unknown))
        assertEquals("Retry must be absent for unknown", 0, nodeCount(str(R.string.retry_button)))
    }

    // ---- Retry-where-allowed: user-initiated exactly once, dismisses ----

    @Test
    fun retryNow_click_invokesOnRetryOnceAndDismisses() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.retryNow),
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.retry_button)).performClick()
        composeRule.waitForIdle()
        assertEquals("onRetry must fire exactly once", 1, retries)
        assertEquals("dialog must dismiss on retry", 1, dismisses)
    }

    @Test
    fun retryLater_click_invokesOnRetryOnceAndDismisses() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.retryLater),
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.retry_button)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, retries)
        assertEquals(1, dismisses)
    }

    @Test
    fun doNotRetry_closeOnly_onRetryNeverInvoked() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.doNotRetry),
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("onRetry must never fire for doNotRetry", 0, retries)
        assertEquals("close must dismiss once", 1, dismisses)
    }

    // ---- b-fix3 s20 retest defect 3: stays until close, every auto-dismiss path killed ----

    @Test
    fun staysUntilClose_noAutoDismiss_onDismissOnce_noRetry() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.retryNow),
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        composeRule.waitForIdle()
        // message stays until the user closes it: still displayed after idle
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
        composeRule.onNodeWithText(str(R.string.retry_button)).assertIsDisplayed()
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("close must invoke onDismiss once", 1, dismisses)
        assertEquals("close must NEVER invoke onRetry", 0, retries)
    }

    // ---- no-auto-redial on dismiss/close ----

    @Test
    fun backDismiss_onDismissRequest_only_noRetry() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.retryNow),
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .uiAutomation.executeShellCommand("input keyevent 4")
        composeRule.waitForIdle()
        composeRule.waitForIdle()
        assertEquals("back must dismiss once", 1, dismisses)
        assertEquals("back must NEVER retry", 0, retries)
    }

    // ---- tappable while shown ----

    @Test
    fun earlyRetryClick_beforeAutoDismissStillInvokesOnRetry() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.retryNow),
            autoDismissMillis = 250L,
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.retry_button)).performClick()
        composeRule.waitForIdle()
        assertEquals("early Retry must invoke onRetry once", 1, retries)
        assertEquals("early Retry must dismiss", 1, dismisses)
    }

    @Test
    fun retryAndClose_bothTappableWhileShown_whenRetryAllowed() {
        var retries = 0
        var dismisses = 0
        setDialog(
            verdict = failure(retry = RetryAdvice.retryNow),
            onRetry = { retries++ },
            onDismiss = { dismisses++ },
        )
        composeRule.onNodeWithText(str(R.string.retry_button)).assertIsDisplayed()
        composeRule.onNodeWithText(str(R.string.close)).assertIsDisplayed()
        composeRule.onNodeWithText(str(R.string.close)).performClick()
        composeRule.waitForIdle()
        assertEquals("close must not retry", 0, retries)
        assertEquals("close must dismiss", 1, dismisses)
    }
}
