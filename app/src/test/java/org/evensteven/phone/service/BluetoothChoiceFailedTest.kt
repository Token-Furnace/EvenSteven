package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.BluetoothChoiceWatch
import org.evensteven.phone.sip.BluetoothChoiceWatch.Event
import org.evensteven.phone.ui.incall.reportedRouteDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #831: the failed switch of the S20, through the real call transitions to the button. */
class BluetoothChoiceFailedTest {

    private fun source(path: String) =
        listOf(File("src/main/java/$path"), File("app/src/main/java/$path")).first { it.exists() }.readText()

    @Test
    fun theButtonSaysThatTheSwitchFailedAfterTelecomWentBackToThePhone() {
        val watch = BluetoothChoiceWatch()
        var call = CALL
        fun request(route: AudioRoute) { call = SipCallTransitions.audioRouteRequested(call, route)!! }
        fun engine(requested: AudioRoute, playback: AudioRoute?) {
            call = SipCallTransitions.audioRouteReported(call, CALL.callId, requested, playback, playback)!!
            watch.on(Event.Confirmed(CALL.callId, playback))
        }
        fun telecom(route: AudioRoute, atMs: Long) {
            request(route)
            watch.on(Event.Reported(CALL.callId, route, repeating = false, atMs = atMs))
        }
        fun display() = reportedRouteDisplay(
            requested = call.requestedAudioRoute,
            confirmedPlayback = call.confirmedAudioRoute,
            confirmedCapture = call.confirmedCaptureAudioRoute,
            legacyFallback = call.audioRoute,
            actualPlayback = call.requestedAudioRoute, // Android named the wanted device throughout
            bluetoothChoiceFailed = watch.state == BluetoothChoiceWatch.State.Failed(call.callId)
        )

        watch.on(Event.Chosen(CALL.callId, AudioRoute.BLUETOOTH, 0))
        request(AudioRoute.BLUETOOTH)
        telecom(AudioRoute.BLUETOOTH, 30)
        engine(AudioRoute.BLUETOOTH, null)
        assertFalse(display().switchFailed)

        telecom(AudioRoute.EARPIECE, 5_040)
        engine(AudioRoute.EARPIECE, AudioRoute.EARPIECE)
        assertEquals(AudioRoute.EARPIECE, display().primary)
        assertTrue(display().switchFailed)

        watch.on(Event.Shown)
        assertFalse(display().switchFailed)
    }

    @Test
    fun choiceConfirmationAndTelecomReportReachTheWatchAndTheScreen() {
        val coordinator = source("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        for (event in listOf("Chosen", "Refused", "Confirmed", "Reported", "RepeatDropped", "Shown")) {
            assertTrue(event, "BluetoothChoiceWatch.Event.$event" in coordinator)
        }
        assertTrue(
            "bluetoothChoiceFailed = bluetoothFailedCallId == primary.callId" in
                source("org/evensteven/phone/ui/incall/InCallActivity.kt")
        )
    }

    private companion object {
        val CALL = UnifiedCallInfo(
            callId = "a",
            transportType = CallTransportType.SIP,
            lineId = null,
            lineLabel = "",
            remoteNumber = "",
            remoteName = "",
            isIncoming = false,
            phase = CallPhase.ACTIVE
        )
    }
}
