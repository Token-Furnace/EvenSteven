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

    private fun noticeTick(): String {
        val start = source.indexOf("private fun startBluetoothHeadsetNoticeTick() {")
        val end = source.indexOf("\n    }", start)
        assertTrue(start >= 0 && end > start)
        return source.substring(start, end)
    }

    @Test
    fun `the policy sees fresh status and runs the recovery once per armed attempt`() {
        val tick = noticeTick()
        assertTrue(tick.contains("status = HeadsetStatusRecorder.snapshot()"))
        assertTrue(tick.contains("delayMs = result.recheckAfterMs ?: BLUETOOTH_HEADSET_TICK_MS"))
        assertTrue(tick.contains("if (result.restore && bluetoothMicRecoveryArmed) {\n" +
            "                        bluetoothMicRecoveryArmed = false\n" +
            "                        engine?.restorePhoneMicrophone(info.callId, allowHold = mayAppEndCall(info))"))
    }

    @Test
    fun `the automatic retry never runs on an emergency call`() {
        assertTrue(source.contains("if (result.retry && mayAppEndCall(info)) {"))
    }

    @Test
    fun `lost never recovers`() {
        val tick = noticeTick()
        val start = tick.indexOf("if (result.restore && bluetoothMicRecoveryArmed)")
        val end = tick.indexOf("engine?.restorePhoneMicrophone(", start)
        assertTrue(start >= 0 && end > start)
        val block = tick.substring(start, end)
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
