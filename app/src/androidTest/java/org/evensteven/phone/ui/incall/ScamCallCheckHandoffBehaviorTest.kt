package org.evensteven.phone.ui.incall

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * ES-PEI23 REVIEW obs1 informed-handoff state-transition regressions on the
 * real chip handoff composition (production path, fake browser recorder only -
 * no network, no public submission; made-up 555 sample digits). Scenarios:
 * URL loss/restore without fresh tap opens nothing; swap never carries call A
 * into B; cancel/back open nothing; call ended before confirm auto-dismisses
 * with no open; fresh tap confirm opens the frozen A URL exactly once.
 */
@RunWith(AndroidJUnit4::class)
class ScamCallCheckHandoffBehaviorTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeBrowser : UriHandler {
        val opened = mutableListOf<String>()
        override fun openUri(uri: String) {
            opened += uri
        }
    }

    private val sampleA = "https://scamcallcheck.com/number/12025550143"
    private val sampleB = "https://scamcallcheck.com/number/12025550199"

    private fun verdictA(): ScamCallCheckVerdict =
        ScamCallCheckVerdict(riskLevel = "suspicious", reportCount = 3, canonicalUrl = sampleA)

    private fun verdictB(): ScamCallCheckVerdict =
        ScamCallCheckVerdict(riskLevel = "suspicious", reportCount = 1, canonicalUrl = sampleB)

    private fun callA(): UnifiedCallInfo = UnifiedCallInfo(
        callId = "call-A",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "line",
        remoteNumber = "+12025550143",
        remoteName = "",
        isIncoming = true,
        phase = CallPhase.INCOMING,
        scamVerdict = verdictA()
    )

    private fun callB(): UnifiedCallInfo = UnifiedCallInfo(
        callId = "call-B",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "line",
        remoteNumber = "+12025550199",
        remoteName = "",
        isIncoming = true,
        phase = CallPhase.INCOMING,
        scamVerdict = verdictB()
    )

    @Test
    fun urlLossRestoreWithoutFreshTapOpensNothingFreshTapOpensFrozenAOnce() {
        val browser = FakeBrowser()
        val state = mutableStateOf(callA())
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    ScamCallCheckChip(call = state.value)
                }
            }
        }
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        // URL loss while the dialog is pending: auto-dismiss, zero opens
        state.value = state.value.copy(scamVerdict = verdictA().copy(canonicalUrl = null))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
        assertTrue("zero opens on URL loss", browser.opened.isEmpty())
        // restore the same call's verdict without a fresh tap: dialog must NOT
        // reappear, confirm attempt opens nothing
        state.value = state.value.copy(scamVerdict = verdictA())
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
        assertTrue("zero opens after restore without fresh tap", browser.opened.isEmpty())
        // fresh tap required; confirm opens the frozen A URL exactly once
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        composeRule.onNodeWithTag("scam_check_handoff_open").performClick()
        composeRule.waitForIdle()
        assertEquals("exactly one frozen A URL", listOf(sampleA), browser.opened)
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
    }

    @Test
    fun swapNeverCarriesCallAIntoB() {
        val browser = FakeBrowser()
        val state = mutableStateOf(callA())
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    ScamCallCheckChip(call = state.value)
                }
            }
        }
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        // swap to call B while pending: auto-dismiss, nothing of A opens on B
        state.value = callB()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
        assertTrue("zero opens on swap", browser.opened.isEmpty())
        // fresh tap on B binds B only: confirm opens frozen B once, never A
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        composeRule.onNodeWithTag("scam_check_handoff_open").performClick()
        composeRule.waitForIdle()
        assertEquals("frozen B only", listOf(sampleB), browser.opened)
        assertTrue("no A URL on B", browser.opened.none { it == sampleA })
    }

    @Test
    fun cancelAndBackOpenNothing() {
        val browser = FakeBrowser()
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    ScamCallCheckChip(call = callA())
                }
            }
        }
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        composeRule.onNodeWithTag("scam_check_handoff_cancel").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
        assertTrue("cancel opens nothing", browser.opened.isEmpty())
        // back dismiss while a fresh dialog is pending: opens nothing
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        composeRule.waitForIdle()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
        assertTrue("back opens nothing", browser.opened.isEmpty())
    }

    @Test
    fun callEndedBeforeConfirmAutoDismissesNoOpen() {
        val browser = FakeBrowser()
        val state = mutableStateOf(callA())
        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    ScamCallCheckChip(call = state.value)
                }
            }
        }
        composeRule.onNodeWithTag("scam_check_attribution").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertExists()
        state.value = state.value.copy(phase = CallPhase.ACTIVE)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scam_check_handoff_open").assertDoesNotExist()
        assertTrue("ended before confirm opens nothing", browser.opened.isEmpty())
    }
}
