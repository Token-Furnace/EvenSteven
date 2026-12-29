package org.evensteven.phone.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #750 proof (Recents call-back surface): isolated, no-dial emulator checks that
 * the dialpad availability rule greys the call-back BEFORE the tap when the only
 * lines are offline SIP / no-service SIM, the reason is live inline and in
 * TalkBack, and a tap starts no call. Fakes only: the call-back lambda records
 * the tap instead of dialling, and emergency numbers stay enabled (negative
 * control). Assumes an English test locale like DialpadCallButtonsSemanticsTest.
 */
class RecentsCallBackGreyNoDialProofTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun record(remoteNumber: String = "+15550100") = UnifiedCallRecord(
        uniqueKey = "proof_750_recents",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM 1",
        remoteNumber = remoteNumber,
        remoteName = "Proof Caller",
        direction = CallDirection.INCOMING,
        outcome = CallOutcome.ANSWERED,
        timestampMs = 1_700_000_000_000L,
        durationSec = 0L
    )

    private fun sipOffline(): SipLineDescriptor = SipLineDescriptor(
        accountId = "pbx",
        displayName = "PBX",
        username = "101",
        domain = "pbx.example.org",
        enabled = true,
        registrationState = RegistrationState.UNREGISTERED
    )

    private fun simNoService(): SimLineDescriptor = SimLineDescriptor(
        id = org.evensteven.phone.model.CallLineId.Sim(
            "com.example",
            "com.example.TelephonyConnectionService",
            "sub-1",
            0
        ),
        slotIndex = 0,
        systemLabel = "SIM 1",
        serviceState = SimServiceState.OUT_OF_SERVICE
    )

    private fun card(
        lines: AvailableLinesSnapshot,
        remoteNumber: String = "+15550100",
        emergency: EmergencyNumberDetector = EmergencyNumberDetector { false },
        onCallBack: () -> Unit = { error("no dialing in proof") }
    ) {
        composeRule.setContent {
            MaterialTheme {
                RecentsCallCardSheet(
                    record = record(remoteNumber),
                    contacts = emptyList(),
                    availableLines = lines,
                    isEmergencyNumber = { number -> emergency.isEmergencyNumber(number) },
                    onCallBack = onCallBack,
                    onStar = {},
                    blocked = null,
                    onSetBlocked = {},
                    onDelete = {},
                    onDismiss = {},
                    onViewTranscript = null
                )
            }
        }
    }

    /** Tap exactly once, tolerating a disabled node whose click action is absent. */
    private fun tapIgnoringDisabled(tag: String) {
        val node = composeRule.onNodeWithTag(tag)
        node.assertIsNotEnabled()
        runCatching { node.performClick() }
    }

    private fun reasonShown(text: String) {
        assertTrue(
            "reason '$text' must render inline",
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun offlineSipOnlyGreysCallBackBeforeTapWithInlineAndTalkBackReason() {
        val taps = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(emptyList(), listOf(sipOffline())),
            onCallBack = { taps += "callback" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("recents_call_card_call_back")
        composeRule.waitForIdle()
        assertTrue("offline SIP must grey the call-back before the tap", taps.isEmpty())
        reasonShown("SIM is unavailable")
        composeRule.onNodeWithContentDescription("Call back unavailable: SIM is unavailable")
            .assertIsDisplayed()
    }

    @Test
    fun sipLikeNumberWithOfflineSipGreysCallBackBeforeTap() {
        val taps = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(emptyList(), listOf(sipOffline())),
            remoteNumber = "alice@pbx.example.org",
            onCallBack = { taps += "callback" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("recents_call_card_call_back")
        composeRule.waitForIdle()
        assertTrue("offline SIP must grey a SIP-like call-back before the tap", taps.isEmpty())
        reasonShown("PBX is offline")
    }

    @Test
    fun noServiceSimGreysCallBackBeforeTapWithInlineAndTalkBackReason() {
        val taps = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(listOf(simNoService()), emptyList()),
            onCallBack = { taps += "callback" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("recents_call_card_call_back")
        composeRule.waitForIdle()
        assertTrue("no-service SIM must grey the call-back before the tap", taps.isEmpty())
        reasonShown("SIM 1 has no service")
        composeRule.onNodeWithContentDescription("Call back unavailable: SIM 1 has no service")
            .assertIsDisplayed()
    }

    @Test
    fun emergencyCallBackStaysEnabledNegativeControl() {
        val taps = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(listOf(simNoService()), emptyList()),
            remoteNumber = "911",
            emergency = EmergencyNumberDetector { it == "911" },
            onCallBack = { taps += "callback" }
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_call_back").performClick()
        composeRule.waitForIdle()
        assertTrue("emergency must never be greyed by line state", taps == listOf("callback"))
    }

    @Test
    fun registeredSipKeepsCallBackEnabledPositiveControl() {
        val taps = mutableListOf<String>()
        val registered = sipOffline().copy(registrationState = RegistrationState.REGISTERED)
        card(
            lines = AvailableLinesSnapshot(emptyList(), listOf(registered)),
            onCallBack = { taps += "callback" }
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("recents_call_card_call_back").performClick()
        composeRule.waitForIdle()
        assertTrue("registered SIP keeps the call-back enabled", taps == listOf("callback"))
    }
}
