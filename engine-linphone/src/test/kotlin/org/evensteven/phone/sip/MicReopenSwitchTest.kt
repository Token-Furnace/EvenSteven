package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249mic suggestion 1 failing-first pins: the reopen lever must REALLY stop
 * and start the mic stream — switch the call's input device to another
 * record-capable device and back through the exposed SDK surface (stop+start
 * #1 on the other device, stop+start #2 back on the original). The old lever
 * (device-list refresh + same-device re-assert + audioRouteChanged) never
 * restarted a stream opened without permission (S25 2/2 FAIL: notice cleared
 * on Invoked but PBX 0 packets). RED on the stacked head -> GREEN with the fix.
 */
class MicReopenSwitchTest {

    private val engine: String = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    private val reopen: String
        get() = engine.substringAfter("override fun reopenMicCapture(key: String)")

    @Test
    fun reopenSwitchRecordsStopStartDeviceSwitchAndBack() {
        val switch = engine.substringAfter("private fun switchInputDeviceAndBack")
            .substringBefore("\n    override fun canHold")
        assertTrue("switch helper exists", switch.isNotEmpty())
        assertTrue(
            "the switch must go to another record-capable device first (stop+start #1)",
            switch.contains("call.inputAudioDevice = other")
        )
        assertTrue(
            "the switch must come back to the original device (stop+start #2)",
            switch.contains("call.inputAudioDevice = cur")
        )
        val toOther = switch.indexOf("call.inputAudioDevice = other")
        val back = switch.indexOf("call.inputAudioDevice = cur")
        assertTrue("switch-to-other precedes switch-back", toOther >= 0 && back > toOther)
        assertTrue(
            "only record-capable devices are switch candidates",
            switch.contains("CapabilityRecord")
        )
        assertTrue(
            "a different device id forces the SDK restart (equality no-op otherwise)",
            switch.contains("it.id != cur.id")
        )
    }

    @Test
    fun reopenSwitchPrefersSameKindAndFallsBackToReinviteWithoutAlternateDevice() {
        val switch = engine.substringAfter("private fun switchInputDeviceAndBack")
            .substringBefore("\n    override fun canHold")
        assertTrue(
            "same-kind alternate preferred",
            switch.contains("toAudioDeviceKind(it.type) == toAudioDeviceKind(cur.type)")
        )
        assertTrue(
            "no alternate capture device falls back to the re-INVITE path",
            switch.contains("call.update(params)")
        )
        assertTrue(
            "lab audio must skip the device switch (file filters own the graph)",
            switch.contains("labAudioKey != null")
        )
        assertTrue(
            "core-routed input switches at core level",
            switch.contains("core.inputAudioDevice = other")
        )
    }

    @Test
    fun reopenStillKeepsTheNotifyPrecedentAfterTheSwitch() {
        assertTrue(reopen.contains("core.reloadSoundDevices()"))
        assertTrue(reopen.contains("core.audioRouteChanged()"))
        assertTrue(reopen.contains("call.inputAudioDevice = input"))
        assertTrue(reopen.contains("switchInputDeviceAndBack(call, key)"))
    }

    @Test
    fun reopenSwitchNeverLogsDeviceNamesOrIds() {
        val switch = engine.substringAfter("private fun switchInputDeviceAndBack")
            .substringBefore("\n    override fun canHold")
        assertFalse(
            "device ids must not be logged (privacy)",
            switch.contains(".id}")
        )
        assertFalse(
            "device names must not be logged (privacy)",
            switch.contains("deviceName")
        )
    }
}
