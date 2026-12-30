package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1477 repair: [LinphoneEngine.restorePhoneMicrophone] cannot run on the host
 * JVM, so its side is read from the source; the ordering pins below keep the
 * release -> reselect -> rebuild sequence from weakening.
 */
class LinphoneMicRestoreTest {

    private val source = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun body(): String {
        val start = source.indexOf("override fun restorePhoneMicrophone(key: String, allowHold: Boolean) {")
        assertTrue("missing restorePhoneMicrophone", start >= 0)
        val end = source.indexOf("\n    }", start)
        assertTrue("missing end", end > start)
        return source.substring(start, end)
    }

    @Test
    fun `guards come before any platform call`() {
        val b = body()
        assertTrue(b.contains("if (closedFlag || shutdownInProgress || labAudioKey != null || key in endedKeys) return"))
        assertTrue(b.indexOf("closedFlag") < b.indexOf("releaseBluetoothCommDeviceIfNeeded"))
    }

    @Test
    fun `a working link is never touched`() {
        val b = body()
        assertTrue(b.contains("if (bluetoothAudioConnectedNow() || commDeviceIsBleHeadset()) return // never touch a working link"))
    }

    @Test
    fun `release before reselect before rebuild`() {
        val b = body()
        val cancelAt = b.indexOf("cancelBluetoothRetry(key)")
        val releaseAt = b.indexOf("releaseBluetoothCommDeviceIfNeeded(AudioRoute.EARPIECE, key, clearFailedBefore = true)")
        val reselectAt = b.indexOf("selectAudioDevices(AudioRoute.EARPIECE, call.outputAudioDevice?.id)")
        val rebuildAt = b.indexOf("reopenMicCapture(key)")
        assertTrue(cancelAt >= 0)
        assertTrue(cancelAt < releaseAt)
        assertTrue(releaseAt >= 0)
        assertTrue(reselectAt > releaseAt)
        assertTrue(rebuildAt > reselectAt)
        assertTrue(rebuildAt > b.indexOf("core.audioRouteChanged()"))
    }

    @Test
    fun `the recovery cancels the retry and its link wait and leaves Bluetooth`() {
        val b = body()
        val cancel = b.substringBefore("releaseBluetoothCommDeviceIfNeeded")
        assertTrue(cancel.contains("cancelBluetoothRetry(key)"))
        assertTrue(cancel.contains("if (bluetoothLinkWait.pendingKey == key) bluetoothLinkWait.cancel()"))
        assertTrue(cancel.contains("setBluetoothCycle(key, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH)"))
    }

    @Test
    fun `an emergency recovery skips the hold`() {
        val b = body()
        assertTrue(b.contains("if (allowHold) reopenMicCapture(key)"))
        assertFalse(b.contains("reopenMicCapture(key)\n"))
    }

    @Test
    fun `a dead bluetooth output moves to the phone output`() {
        val b = body()
        assertTrue(b.contains("val outputIsDeadBluetooth = outputIsBluetooth(call) && !bluetoothAudioConnectedNow() &&"))
        assertTrue(b.contains("!commDeviceIsBleHeadset()"))
        val cut = b.substringAfter("outputIsDeadBluetooth")
        assertTrue(cut.contains("phoneOutput?.let { call.outputAudioDevice = it }"))
    }

    @Test
    fun `a bluetooth capture moves to the phone capture`() {
        val b = body()
        assertTrue(b.contains("val inputIsBluetooth = !commDeviceIsBleHeadset() &&"))
        assertTrue(b.contains("selection.input?.let { call.inputAudioDevice = it }"))
    }

    @Test
    fun `the sdk is notified only of an actual release`() {
        val b = body()
        assertTrue(b.contains("BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(release)"))
        assertTrue(b.contains("runCatching { core.audioRouteChanged() }"))
    }

    @Test
    fun `the rebuild is the mic reopen hold, never a plain device change alone`() {
        val b = body()
        assertTrue(b.contains("reopenMicCapture(key)"))
        assertFalse(b.substringAfter("reopenMicCapture(key)").contains("core.audioRouteChanged()"))
    }

    @Test fun restoredDevicesAreReportedBeforeReopeningTheStreams() {
        val b = body()
        val changed = b.indexOf("core.audioRouteChanged()")
        val output = b.indexOf("call.outputAudioDevice?.type", changed)
        val input = b.indexOf("call.inputAudioDevice?.type", changed)
        val report = b.indexOf("listener.onAudioRouteReported(", changed)
        assertTrue("report actual playback and capture after routing", changed >= 0 &&
            output > changed && input > changed && report > maxOf(output, input))
        assertTrue(report < b.indexOf("reopenMicCapture(key)"))
    }
}
