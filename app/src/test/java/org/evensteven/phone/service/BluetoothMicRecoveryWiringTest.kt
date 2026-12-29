package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1477 repair wiring pins: a refused voice link gives the microphone back to
 * the phone once per failed Bluetooth attempt, never on an emergency call, and
 * only while Android actually delivered a refusal (HeadsetStatusRecorderTest).
 */
class BluetoothMicRecoveryWiringTest {

    private val source = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun `the failed notice runs the microphone recovery once per armed attempt`() {
        val recovery = "notice == BluetoothHeadsetNoticePolicy.Notice.NOT_CONNECTED &&\n" +
            "                        bluetoothMicRecoveryArmed &&\n" +
            "                        HeadsetStatusRecorder.refusedVoiceLink()"
        assertTrue(source.contains(recovery))
        assertTrue(
            source.contains(
                "bluetoothMicRecoveryArmed = false\n" +
                    "                        engine?.restorePhoneMicrophone(info.callId, allowHold = mayAppEndCall(info))"
            )
        )
    }

    @Test
    fun `the automatic retry never runs on an emergency call`() {
        assertTrue(source.contains("if (result.retry && mayAppEndCall(info)) {"))
    }

    @Test
    fun `lost never recovers`() {
        val block = source.substringAfter(
            "if (notice == BluetoothHeadsetNoticePolicy.Notice.NOT_CONNECTED &&"
        ).substringBefore("// #1477 Shri GO: More-info status line")
        assertFalse(block.contains("Notice.LOST"))
    }

    @Test
    fun `the automatic retry arms the recovery before dispatching`() {
        val tick = source.substringAfter("if (result.retry && mayAppEndCall(info)) {")
            .substringBefore("engine?.retryHeadsetAudio(info.callId)")
        assertTrue(tick.contains("bluetoothMicRecoveryArmed = true"))
    }

    @Test
    fun `try headset arms the recovery before dispatching`() {
        val tap = source.substringAfter("fun tryBluetoothHeadset() {")
            .substringBefore("engine?.retryHeadsetAudio(it.callId)")
        assertTrue(tap.contains("bluetoothMicRecoveryArmed = true"))
    }

    @Test
    fun `a dispatched bluetooth route arms the recovery`() {
        assertTrue(source.contains("if (route == AudioRoute.BLUETOOTH) bluetoothMicRecoveryArmed = true"))
    }

    @Test
    fun `the bluetooth request is marked at all three places and the tick leaves a watch out`() {
        val marks = source.split("BluetoothHeadsetNoticePolicy.markBluetoothRequested(").size - 1
        assertEquals(3, marks)
        assertTrue(source.contains("engine?.connectedCallHeadsetNotWatch() == true"))
    }

    @Test
    fun `a new call starts with the recovery disarmed`() {
        val reset = source.substringAfter("_bluetoothHeadsetStatus.value = null")
            .substringBefore("return bluetoothHeadsetNoticeState")
        assertTrue(reset.contains("bluetoothMicRecoveryArmed = false"))
    }
}
