package org.evensteven.phone.ui.contacts

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.events.EvenStevenEventDispatcher
import org.evensteven.events.EvenStevenNoOpEventSink
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.ui.seam.EvenStevenEventSinkSeam
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #750 proof (contacts card surface): isolated, no-dial emulator checks that the
 * dialpad availability rule greys every contact-card call target BEFORE the tap
 * when the only lines are offline SIP / no-service SIM, reasons are live inline
 * and in TalkBack, and taps start no call. Fakes only: call lambdas record taps
 * instead of dialling; emergency stays enabled (negative control). Assumes an
 * English test locale like DialpadCallButtonsSemanticsTest.
 */
class ContactCardGreyNoDialProofTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val sink = object : EvenStevenEventSinkSeam {
        override fun press(tag: String, before: String?, after: String?, key: String?, screen: String) = null
        override fun text(kind: String, text: String, screen: String) = null
        override val dispatcher = EvenStevenEventDispatcher(EvenStevenNoOpEventSink)
    }

    private fun contact(number: String = "+12025550101") = GroupedContact(
        contactId = 1L,
        name = "Ada Proof",
        numbers = listOf(
            DeviceContact(id = "c1", name = "Ada Proof", number = number)
        ),
        emails = emptyList(),
        photoUri = null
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
        id = CallLineId.Sim("com.example", "com.example.TelephonyConnectionService", "sub-1", 0),
        slotIndex = 0,
        systemLabel = "SIM 1",
        serviceState = SimServiceState.OUT_OF_SERVICE
    )

    private fun card(
        lines: AvailableLinesSnapshot,
        number: String = "+12025550101",
        emergency: EmergencyNumberDetector = EmergencyNumberDetector { false },
        onCallDefault: (DeviceContact) -> Unit = { error("no dialing in proof") },
        onCallViaLine: (CallLineId, DeviceContact) -> Unit = { _, _ -> error("no dialing in proof") }
    ) {
        composeRule.setContent {
            MaterialTheme {
                ContactCardSheet(
                    contact = contact(number),
                    lines = lines,
                    emergencyDetector = emergency,
                    recentHistory = emptyList(),
                    onCallDefault = onCallDefault,
                    onCallViaLine = onCallViaLine,
                    onOpenInDialpad = {},
                    onAddToFavorites = {},
                    onDismiss = {},
                    eventsSink = sink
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
    fun offlineSipOnlyGreysDefaultCallCircleBeforeTapWithInlineReason() {
        val calls = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(emptyList(), listOf(sipOffline())),
            onCallDefault = { calls += "default" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("contact_card_action_call")
        tapIgnoringDisabled("contact_card_number_call_0")
        composeRule.waitForIdle()
        assertTrue("offline SIP must grey the default call before the tap", calls.isEmpty())
        reasonShown("SIM is unavailable")
    }

    @Test
    fun sipLikeContactWithOfflineSipGreysDefaultCallCircleBeforeTap() {
        val calls = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(emptyList(), listOf(sipOffline())),
            number = "alice@pbx.example.org",
            onCallDefault = { calls += "default" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("contact_card_action_call")
        composeRule.waitForIdle()
        assertTrue("offline SIP must grey a SIP-like default call before the tap", calls.isEmpty())
        reasonShown("PBX is offline")
    }

    @Test
    fun noServiceSimRowIsDisabledBeforeTapWithInlineReason() {
        val viaLine = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(listOf(simNoService()), emptyList()),
            onCallViaLine = { _, _ -> viaLine += "row" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("contact_card_sim_line_0")
        composeRule.waitForIdle()
        assertTrue("no-service SIM row must be disabled before the tap", viaLine.isEmpty())
        reasonShown("SIM 1 has no service")
    }

    @Test
    fun offlineSipRowIsDisabledBeforeTapWithInlineReason() {
        val viaLine = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(emptyList(), listOf(sipOffline())),
            onCallViaLine = { _, _ -> viaLine += "row" }
        )
        composeRule.waitForIdle()
        tapIgnoringDisabled("contact_card_sip_line_0")
        composeRule.waitForIdle()
        assertTrue("offline SIP row must be disabled before the tap", viaLine.isEmpty())
        reasonShown("PBX is offline")
    }

    @Test
    fun emergencyCallCircleStaysEnabledNegativeControl() {
        val calls = mutableListOf<String>()
        card(
            lines = AvailableLinesSnapshot(listOf(simNoService()), emptyList()),
            number = "911",
            emergency = EmergencyNumberDetector { it == "911" },
            onCallDefault = { calls += "default" }
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("contact_card_action_call").performClick()
        composeRule.waitForIdle()
        assertTrue("emergency must never be greyed by line state", calls == listOf("default"))
    }
}
