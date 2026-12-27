package org.evensteven.phone.ui.dialpad

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.junit.Rule
import org.junit.Test

/**
 * Issue #1262: no video button may exist on lines that cannot do video.
 * Wiring-level absence tests (compile-proven androidTest; device retest owed):
 * the dual row hides its video button, and the selected-SIP pair is not offered
 * at all for an incapable line.
 */
class DialpadVideoButtonAbsenceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val simId = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val capableId = CallLineId.Sip("sip_capable")
    private val videoOffId = CallLineId.Sip("sip_video_off")

    private val sim = SimLineDescriptor(simId, 0, "Carrier A", customName = "Personal", phoneNumber = "+12025550101")

    private fun sip(accountId: String, domain: String, videoEnabled: Boolean = true) = SipLineDescriptor(
        accountId = accountId,
        displayName = "Line $accountId",
        username = "101",
        domain = domain,
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK",
        videoEnabled = videoEnabled
    )

    private val capable = sip(capableId.accountId, "pbx.lab.example.net")
    private val videoOff = sip(videoOffId.accountId, "pbx.lab.example.net", videoEnabled = false)

    @Test
    fun dualRow_hidesVideoButtonForIncapableLine() {
        composeRule.setContent {
            MaterialTheme {
                DialpadDualCallButtons(
                    state = DualCallButtonState(canCallSim = true, canCallSip = true),
                    simButtonLabel = DialpadSimButtonLabel.GenericCallViaSim,
                    onSimClick = {},
                    onSipAudioClick = {},
                    onSipVideoClick = {},
                    showVideoButton = false
                )
            }
        }
        composeRule.onNodeWithTag("dialpad_dual_sip_video_button").assertDoesNotExist()
        composeRule.onNodeWithTag("dialpad_dual_sip_audio_button").assertExists()
    }

    @Test
    fun dualRow_keepsVideoButtonForCapableLine() {
        composeRule.setContent {
            MaterialTheme {
                DialpadDualCallButtons(
                    state = DualCallButtonState(canCallSim = true, canCallSip = true),
                    simButtonLabel = DialpadSimButtonLabel.GenericCallViaSim,
                    onSimClick = {},
                    onSipAudioClick = {},
                    onSipVideoClick = {},
                    showVideoButton = true
                )
            }
        }
        composeRule.onNodeWithTag("dialpad_dual_sip_video_button").assertExists()
    }

    @Test
    fun selectedSipPair_notOfferedForIncapableLine() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim), sips = listOf(videoOff))
        composeRule.setContent {
            MaterialTheme {
                DialpadSheet(
                    initialNumber = "200",
                    lines = lines,
                    selectedLineId = videoOffId,
                    forceEmergencyViaSim = false,
                    listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                    callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                    skin = DialpadSkin.MATERIAL_PILLS,
                    emergencyDetector = EmergencyNumberDetector { false },
                    contacts = emptyList(),
                    onSelectLine = {},
                    onCall = { _, _, _, _ -> },
                    onDismiss = {}
                )
            }
        }
        composeRule.onNodeWithTag("dialpad_sip_video_button").assertDoesNotExist()
    }

    @Test
    fun selectedSipPair_offeredForCapableLine() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim), sips = listOf(capable))
        composeRule.setContent {
            MaterialTheme {
                DialpadSheet(
                    initialNumber = "200",
                    lines = lines,
                    selectedLineId = capableId,
                    forceEmergencyViaSim = false,
                    listTapBehavior = ListTapBehavior.SMART_REMEMBER,
                    callButtonMode = DialpadCallButtonMode.SELECTED_LINE,
                    skin = DialpadSkin.MATERIAL_PILLS,
                    emergencyDetector = EmergencyNumberDetector { false },
                    contacts = emptyList(),
                    onSelectLine = {},
                    onCall = { _, _, _, _ -> },
                    onDismiss = {}
                )
            }
        }
        composeRule.onNodeWithTag("dialpad_sip_video_button").assertExists()
    }
}
