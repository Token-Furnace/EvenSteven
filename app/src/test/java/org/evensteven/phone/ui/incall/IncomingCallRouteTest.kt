package org.evensteven.phone.ui.incall

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.evensteven.phone.R
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.service.UnifiedCallComposer
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [32])
class IncomingCallRouteTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun cellularShowsReceivingSlotApartFromCaller() {
        val call = incoming(CallTransportType.CELLULAR, CallLineId.Sim("telecom", "private-handle"), "SIM 2")
        show(call) {
            assertRoute("Mobile call (SIM)", "SIM 2")
            compose.onAllNodes(hasText("private-handle")).assertCountEquals(0)
        }
    }

    @Test
    fun sipAccountRemainsVisibleAtLargeFontAndSeparateFromTls() {
        val account = "Long receiving account name for the test office"
        val call = incoming(CallTransportType.SIP, CallLineId.Sip("private-account"), account, "TLS")
        show(call, fontScale = 2f) { activity ->
            val route = assertRoute("Internet call (SIP)", account)
            assertNotEquals(route, compose.onNode(hasText("TLS")).assertIsDisplayed().fetchSemanticsNode().id)
            compose.onAllNodes(hasText("private-account")).assertCountEquals(0)
            compose.onNode(hasText(activity.getString(R.string.answer)) and hasClickAction()).assertIsDisplayed()
            compose.onNode(hasText(activity.getString(R.string.decline)) and hasClickAction()).assertIsDisplayed()
        }
    }

    @Test
    fun withheldCellularLineShowsTransportWithoutGuessingSlot() {
        show(incoming(CallTransportType.CELLULAR, null, "Unverified SIM 1")) { activity ->
            compose.onAllNodes(hasText(activity.getString(R.string.incoming_route_sim))).assertCountEquals(1)
            compose.onAllNodes(hasText("Unverified SIM 1")).assertCountEquals(0)
        }
    }

    @Test
    fun mismatchedLineAndGenericSipDetailDoNotAddIdentity() {
        val call = incoming(CallTransportType.SIP, CallLineId.Sim("telecom", "stale"), "Wrong line", "SIP")
        show(call) { activity ->
            compose.onAllNodes(hasText(activity.getString(R.string.incoming_route_sip))).assertCountEquals(1)
            compose.onAllNodes(hasText("Wrong line")).assertCountEquals(0)
        }
    }

    @Test
    @Config(qualifiers = "de-rDE")
    fun germanIncomingRouteUsesLocalizedTitle() {
        show(incoming(CallTransportType.CELLULAR, null, "SIM")) {
            compose.onNode(hasText("Mobilfunkanruf (SIM)")).assertIsDisplayed()
        }
    }

    @Test
    fun twoIncomingCallsWithTheSameLabelKeepDistinctRoutes() {
        val mobile = incoming(CallTransportType.CELLULAR, CallLineId.Sim("telecom", "id"), "Office")
        val sip = incoming(CallTransportType.SIP, CallLineId.Sip("account"), "Office").copy(callId = "second")
        val state = UnifiedCallComposer.compose(mobile, null, sip)
        show(requireNotNull(state.primaryCall), secondary = state.secondaryCall) { activity ->
            compose.onNode(hasText("Mobile call (SIM)") and hasText("Office")).assertIsDisplayed()
            val phase = activity.getString(CallPhase.INCOMING.labelRes)
            compose.onNode(hasText("Internet call (SIP) • $phase • Office")).assertIsDisplayed()
        }
    }

    @Test
    fun missingSecondaryAccountNeverBorrowsThePrimaryLabel() {
        val sip = incoming(CallTransportType.SIP, CallLineId.Sip("account"), "Office")
        val mobile = incoming(CallTransportType.CELLULAR, null, "Unknown slot").copy(phase = CallPhase.ON_HOLD)
        val state = UnifiedCallComposer.compose(mobile, null, sip)
        show(requireNotNull(state.primaryCall), secondary = state.secondaryCall) { activity ->
            val phase = activity.getString(CallPhase.ON_HOLD.labelRes)
            compose.onNode(hasText("Mobile call (SIM) • $phase")).assertIsDisplayed()
            compose.onAllNodes(hasText("Unknown slot", substring = true)).assertCountEquals(0)
        }
    }

    private fun assertRoute(transport: String, label: String): Int {
        val route = compose.onNode(hasText(transport) and hasText(label))
            .assertIsDisplayed().fetchSemanticsNode().id
        assertNotEquals(route, compose.onNode(hasText("Fixture caller")).fetchSemanticsNode().id)
        return route
    }

    private fun incoming(
        type: CallTransportType,
        line: CallLineId?,
        label: String,
        detail: String = "",
    ) = UnifiedCallInfo(
        callId = "synthetic",
        transportType = type,
        lineId = line,
        lineLabel = label,
        detailBadge = detail,
        remoteNumber = "fixture",
        remoteName = "Fixture caller",
        isIncoming = true,
        phase = CallPhase.INCOMING,
    )

    private fun show(call: UnifiedCallInfo, fontScale: Float = 1f, secondary: SecondaryCallInfo? = null, verify: (ComponentActivity) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    PixelInCallScreen(
                        call = call,
                        secondary = secondary,
                        isOled = false,
                        showKeypad = false,
                        onToggleKeypad = {},
                        onAnswer = {},
                        onAnswerVideo = {},
                        onDecline = {},
                        onHangup = {},
                        onToggleMute = {},
                        onToggleHold = {},
                        onToggleVideo = {},
                        onRespondVideoUpgrade = {},
                        onSwitchCamera = {},
                        onBindVideoWindows = { _, _ -> },
                        onVerifyZrtp = {},
                        onLoadSipCallStats = { null },
                        onSwap = {},
                        onMerge = {},
                        onSelectAudioRoute = {},
                        dtmfTyped = "",
                        onDtmfDigit = {},
                    )
                }
            }
            verify(activity)
        } finally {
            controller.close()
        }
    }
}
