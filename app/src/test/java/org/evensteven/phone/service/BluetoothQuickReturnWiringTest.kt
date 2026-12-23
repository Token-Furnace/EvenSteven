package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831: where the headset repeat is connected (source-order style of
 * RouteEchoDedupeWiringTest). The decision itself is tested in BluetoothQuickReturnTest.
 */
class BluetoothQuickReturnWiringTest {

    private fun source(path: String) =
        listOf(File("src/main/java/$path"), File("app/src/main/java/$path")).first { it.exists() }.readText()

    private val coordinator = source("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    private val service = source("org/evensteven/phone/telecom/VoipConnectionService.kt")

    private fun function(start: String) = coordinator.substringAfter(start, "").substringBefore("\n    }\n")

    private fun assertOrder(text: String, vararg parts: String) {
        var from = 0
        for (part in parts) {
            val at = text.indexOf(part, from)
            assertTrue("missing or out of order: $part", at >= 0)
            from = at + part.length
        }
    }

    @Test
    fun aTapStopsThePlannedRepeatAndIsNotedBeforeItIsApplied() {
        assertOrder(
            function("private fun selectSipAudioRoute(route: AudioRoute) {"),
            "bluetoothRepeatJob?.cancel()",
            "BluetoothQuickReturn.Event.Chosen(",
            "linkKept = bluetoothLeaveJob?.isActive == true",
            "applySipAudioRoute(route)",
            "movePlayerOffBluetooth(callId, route)",
            "BluetoothQuickReturn.Event.Chosen(",
            "applySipAudioRoute(route)"
        )
    }

    @Test
    fun everyRefusalEndsTheRequest() {
        assertOrder(
            function("private fun refuseBluetoothRoute("),
            "bluetoothQuickReturn.on(BluetoothQuickReturn.Event.Refused)",
            "_lastStrictError.value ="
        )
    }

    @Test
    fun theRepeatAsksTheMachineAfterTheDelayAndNotForAHeldCall() {
        assertOrder(
            function("private fun startBluetoothRepeatDelay() {"),
            "delay(BluetoothQuickReturn.REPEAT_DELAY_MS)",
            "call?.isOnHold == false",
            "CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE -> true",
            "BluetoothQuickReturn.Event.RepeatDue(call?.callId, active)",
            "if (action != BluetoothQuickReturn.Action.REPEAT) return@launch",
            "applySipAudioRoute(AudioRoute.BLUETOOTH)"
        )
    }

    @Test
    fun telecomReportsReachTheMachineWithItsOwnHeadsetState() {
        assertOrder(
            service,
            "onSipAudioRouteUpdated(currentRoute, available)",
            "repeatBluetoothAfterQuickReturn(",
            "headsetAvailable = AudioRoute.BLUETOOTH in available",
            "linkUp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) state.activeBluetoothDevice != null else null"
        )
    }
}
