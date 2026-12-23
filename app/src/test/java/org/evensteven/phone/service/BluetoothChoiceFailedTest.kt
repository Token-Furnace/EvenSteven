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

    /** One call through the real call transitions, with the reports in the order of the phone. */
    private class Phone {
        val watch = BluetoothChoiceWatch()
        var call: UnifiedCallInfo? = CALL

        fun tap(route: AudioRoute, atMs: Long) {
            watch.on(Event.Chosen(CALL.callId, route, atMs))
            request(route)
        }

        fun telecom(route: AudioRoute, atMs: Long) {
            if (call == null) return // as in repeatBluetoothAfterQuickReturn
            request(route)
            watch.on(Event.Reported(CALL.callId, route, repeating = false, atMs = atMs))
        }

        fun engine(requested: AudioRoute, playback: AudioRoute?) {
            call = SipCallTransitions.audioRouteReported(call, CALL.callId, requested, playback, playback)!!
        }

        private fun request(route: AudioRoute) { call = SipCallTransitions.audioRouteRequested(call!!, route)!! }

        fun display() = call!!.let {
            reportedRouteDisplay(
                requested = it.requestedAudioRoute,
                confirmedPlayback = it.confirmedAudioRoute,
                confirmedCapture = it.confirmedCaptureAudioRoute,
                legacyFallback = it.audioRoute,
                actualPlayback = it.requestedAudioRoute, // Android named the wanted device throughout
                bluetoothChoiceFailed = watch.state == BluetoothChoiceWatch.State.Failed(it.callId)
            )
        }
    }

    /** S20, 23 December, 17:32:25.199 = 0: the headset service was frozen, so no link opened. */
    @Test
    fun theButtonSaysThatTheSwitchFailedAlthoughTheEngineConfirmedBluetoothForAMoment() {
        val phone = Phone()
        phone.tap(AudioRoute.BLUETOOTH, 0)
        phone.telecom(AudioRoute.BLUETOOTH, 67)
        phone.telecom(AudioRoute.BLUETOOTH, 69)
        phone.engine(AudioRoute.BLUETOOTH, null) // 1,032 ms: unavailable
        assertFalse(phone.display().switchFailed)
        phone.telecom(AudioRoute.BLUETOOTH, 5_041)
        phone.engine(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH) // 5,045 ms: CONFIRMED, no link
        assertFalse(phone.display().switchFailed)
        phone.telecom(AudioRoute.EARPIECE, 5_076)
        phone.engine(AudioRoute.EARPIECE, AudioRoute.EARPIECE) // 5,089 ms
        assertEquals(AudioRoute.EARPIECE, phone.display().primary)
        assertTrue(phone.display().switchFailed)

        phone.watch.on(Event.Shown)
        assertFalse(phone.display().switchFailed)
    }

    @Test
    fun aNormalChangeAndAHeadsetLostAfter30SecondsShowNoFailure() {
        val phone = Phone()
        phone.tap(AudioRoute.BLUETOOTH, 0)
        phone.telecom(AudioRoute.BLUETOOTH, 67)
        phone.engine(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)
        phone.watch.on(Event.LinkOpened) // the S20 can report the link after the engine does
        assertFalse(phone.display().switchFailed)
        phone.watch.on(Event.LinkLost(30_000))
        phone.telecom(AudioRoute.EARPIECE, 30_050)
        phone.engine(AudioRoute.EARPIECE, AudioRoute.EARPIECE)
        assertFalse(phone.display().switchFailed)
    }

    @Test
    fun thePhonePickedOrTheCallEndedAfter3SecondsShowsNoFailure() {
        val phone = Phone()
        phone.tap(AudioRoute.BLUETOOTH, 0)
        phone.telecom(AudioRoute.BLUETOOTH, 67)
        phone.tap(AudioRoute.EARPIECE, 3_000)
        phone.telecom(AudioRoute.EARPIECE, 3_050)
        phone.engine(AudioRoute.EARPIECE, AudioRoute.EARPIECE)
        assertFalse(phone.display().switchFailed)

        val ended = Phone()
        ended.tap(AudioRoute.BLUETOOTH, 0)
        ended.telecom(AudioRoute.BLUETOOTH, 67)
        ended.call = null
        ended.telecom(AudioRoute.EARPIECE, 5_076)
        assertFalse(ended.watch.state is BluetoothChoiceWatch.State.Failed)
    }

    @Test
    fun choiceLinkAndTelecomReportReachTheWatchAndTheScreen() {
        val coordinator = source("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        for (event in listOf("Chosen", "Refused", "LinkOpened", "LinkLost", "Reported", "RepeatDropped", "Shown")) {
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
