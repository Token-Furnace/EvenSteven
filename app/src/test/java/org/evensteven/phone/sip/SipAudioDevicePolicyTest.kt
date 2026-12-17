package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.AudioDevice
import org.evensteven.phone.model.AudioRoute

class SipAudioDevicePolicyTest {

    /** Mirrors how liblinphone enumerates Android devices: one entry per (type, capability). */
    private data class Dev(val name: String, val type: AudioDevice.Type, val play: Boolean, val record: Boolean, val product: String = name.substringBeforeLast("-"))

    private fun select(
        route: AudioRoute,
        devices: List<Dev>,
        current: Dev? = null,
        headsetKey: (Dev) -> Pair<String, String> = { "test-driver" to it.product }
    ) =
        SipAudioDevicePolicy.select(route, devices, { it.type }, { it.play }, { it.record },
            { it.name }, headsetKey, current?.name)

    private val builtinMic = Dev("builtin-mic", AudioDevice.Type.Microphone, play = false, record = true)
    private val earpiece = Dev("earpiece", AudioDevice.Type.Earpiece, play = true, record = false)
    private val speaker = Dev("speaker", AudioDevice.Type.Speaker, play = true, record = false)
    private val btRecord = Dev("bt-sco-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
    private val btPlay = Dev("bt-sco-out", AudioDevice.Type.Bluetooth, play = true, record = false)
    private val headsetRecord = Dev("wired-mic", AudioDevice.Type.Headset, play = false, record = true)
    private val headsetPlay = Dev("wired-out", AudioDevice.Type.Headset, play = true, record = false)
    private val headphones = Dev("headphones", AudioDevice.Type.Headphones, play = true, record = false)

    @Test
    fun bluetoothSelectsScoPlaybackAndScoCapture() {
        // Record entry listed first: the old firstOrNull-by-type picked it as the OUTPUT device.
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, btPlay))
        assertSame(btPlay, sel.output)
        assertSame(btRecord, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun bluetoothWithoutScoMicFallsBackToBuiltinMicAndReportsMismatch() {
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btPlay))
        assertSame(btPlay, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun bluetoothAbsentYieldsNoOutput() {
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker))
        assertNull(sel.output)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun speakerAndEarpieceKeepBuiltinMic() {
        val devices = listOf(btRecord, btPlay, builtinMic, earpiece, speaker)
        val spk = select(AudioRoute.SPEAKER, devices)
        assertSame(speaker, spk.output)
        assertSame(builtinMic, spk.input)
        assertTrue(spk.inputMatchesRoute)

        val ear = select(AudioRoute.EARPIECE, devices)
        assertSame(earpiece, ear.output)
        assertSame(builtinMic, ear.input)
        assertTrue(ear.inputMatchesRoute)
    }

    @Test
    fun switchingBackFromBluetoothMovesCaptureOffSco() {
        val devices = listOf(builtinMic, earpiece, speaker, btRecord, btPlay)
        val bt = select(AudioRoute.BLUETOOTH, devices)
        assertSame(btRecord, bt.input)
        val ear = select(AudioRoute.EARPIECE, devices)
        assertSame(builtinMic, ear.input)
    }

    @Test
    fun wiredHeadsetUsesHeadsetMicWhenPresent() {
        val sel = select(AudioRoute.WIRED_HEADSET, listOf(builtinMic, earpiece, speaker, headsetRecord, headsetPlay))
        assertSame(headsetPlay, sel.output)
        assertSame(headsetRecord, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun headphonesWithoutMicPlayOnHeadphonesAndCaptureOnBuiltinMic() {
        val sel = select(AudioRoute.WIRED_HEADSET, listOf(builtinMic, earpiece, speaker, headphones))
        assertSame(headphones, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun noRecordCapableDeviceLeavesInputNull() {
        val sel = select(AudioRoute.SPEAKER, listOf(earpiece, speaker))
        assertSame(speaker, sel.output)
        assertNull(sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun outputTypesUnchangedFromPreviousRoutePolicy() {
        assertEquals(setOf(AudioDevice.Type.Earpiece), SipAudioDevicePolicy.outputTypes(AudioRoute.EARPIECE))
        assertEquals(setOf(AudioDevice.Type.Speaker), SipAudioDevicePolicy.outputTypes(AudioRoute.SPEAKER))
        assertEquals(setOf(AudioDevice.Type.Bluetooth), SipAudioDevicePolicy.outputTypes(AudioRoute.BLUETOOTH))
        assertEquals(
            setOf(AudioDevice.Type.Headset, AudioDevice.Type.Headphones),
            SipAudioDevicePolicy.outputTypes(AudioRoute.WIRED_HEADSET)
        )
    }

    @Test
    fun matchesTheSelectedBluetoothOutputWhenTheOtherMicrophoneIsListedFirst() {
        val anotherOutput = btPlay.copy(name = "other-out", product = "other")
        val anotherInput = btRecord.copy(name = "other-mic", product = "other")
        val devices = listOf(anotherInput, btPlay, btRecord, anotherOutput, builtinMic)
        assertSame(btRecord, select(AudioRoute.BLUETOOTH, devices).input)
        val selected = select(AudioRoute.BLUETOOTH, devices, anotherOutput)
        assertSame(anotherOutput, selected.output)
        assertSame(anotherInput, selected.input)
    }

    @Test
    fun duplicateProductsDoNotPairAnArbitraryBluetoothMicrophone() {
        val duplicate = btRecord.copy(name = "duplicate-mic")
        val selection = select(AudioRoute.BLUETOOTH, listOf(btPlay, btRecord, duplicate, builtinMic))
        assertSame(builtinMic, selection.input)
        assertFalse(selection.inputMatchesRoute)
    }

    @Test
    fun switchingToEarpieceAfterHeadsetRemovalRestoresTheBuiltInMic() {
        val selection = select(AudioRoute.EARPIECE, listOf(earpiece, builtinMic), btPlay)
        assertSame(earpiece, selection.output)
        assertSame(builtinMic, selection.input)
    }

    @Test
    fun blankDriverDoesNotPairBluetoothCapture() {
        val play = Dev("bt-out", AudioDevice.Type.Bluetooth, play = true, record = false)
        val mic = Dev("bt-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "" to it.product }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun blankProductDoesNotPairBluetoothCapture() {
        val play = Dev("bt-out", AudioDevice.Type.Bluetooth, play = true, record = false)
        val mic = Dev("bt-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "test-driver" to "" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun whitespaceOnlyDriverOrProductDoesNotPair() {
        val play = Dev("bt-out", AudioDevice.Type.Bluetooth, play = true, record = false)
        val mic = Dev("bt-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "   " to "bt" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun keysAreNotTrimmedWhenMatching() {
        val play = Dev("bt-out", AudioDevice.Type.Bluetooth, play = true, record = false)
        val mic = Dev("bt-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { d -> if (d.play) " driver " to "product" else "driver" to "product" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun reversedDeviceOrderStillPairsBluetooth() {
        val devices = listOf(builtinMic, btRecord, btPlay)
        val sel = select(AudioRoute.BLUETOOTH, devices)
        assertSame(btPlay, sel.output)
        assertSame(btRecord, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun reversedKeyOrderDoesNotPair() {
        val play = Dev("bt-out", AudioDevice.Type.Bluetooth, play = true, record = false)
        val mic = Dev("bt-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { d -> if (d.play) "driver" to "product" else "product" to "driver" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun validFullDuplexBluetoothSelectsItself() {
        val full = Dev("bt-full", AudioDevice.Type.Bluetooth, play = true, record = true)
        val devices = listOf(builtinMic, full)
        val sel = select(AudioRoute.BLUETOOTH, devices)
        assertSame(full, sel.output)
        assertSame(full, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun fullDuplexBluetoothWorksWithBlankKey() {
        val full = Dev("bt-full", AudioDevice.Type.Bluetooth, play = true, record = true)
        val devices = listOf(builtinMic, full)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "" to "" }
        assertSame(full, sel.output)
        assertSame(full, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun invalidPairWithNoBuiltinMicLeavesInputNull() {
        val play = Dev("bt-out", AudioDevice.Type.Bluetooth, play = true, record = false)
        val mic = Dev("bt-mic", AudioDevice.Type.Bluetooth, play = false, record = true)
        val devices = listOf(play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "" to "bt" }
        assertSame(play, sel.output)
        assertNull(sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun absentFallbackOnWiredHeadset() {
        val play = Dev("wired-out", AudioDevice.Type.Headset, play = true, record = false)
        val mic = Dev("wired-mic", AudioDevice.Type.Headset, play = false, record = true)
        val devices = listOf(play, mic)
        val sel = select(AudioRoute.WIRED_HEADSET, devices) { "" to "wired" }
        assertSame(play, sel.output)
        assertNull(sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun wiredFullDuplexHeadsetIsBothOutputAndInput() {
        val duplex = Dev("wired-duplex", AudioDevice.Type.Headset, play = true, record = true, product = "wired-duplex")
        val sel = select(AudioRoute.WIRED_HEADSET, listOf(builtinMic, duplex, speaker))
        assertSame(duplex, sel.output)
        assertSame(duplex, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun duplicateBluetoothPlaybackKeysDoNotPairTheRecord() {
        // Two distinct playback ids with the same (driver, product) key: the
        // record entry cannot be attributed to either one, so pairing refuses.
        val duplicatePlay = btPlay.copy(name = "bt-sco-out-duplicate", product = "bt-sco")
        val devices = listOf(btPlay, duplicatePlay, btRecord, builtinMic)
        val sel = select(AudioRoute.BLUETOOTH, devices)
        assertSame(btPlay, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)

        // Even with a current output id, the key-level ambiguity remains.
        val selected = select(AudioRoute.BLUETOOTH, devices, duplicatePlay)
        assertSame(duplicatePlay, selected.output)
        assertSame(builtinMic, selected.input)
        assertFalse(selected.inputMatchesRoute)
    }

    @Test
    fun orphanBluetoothRecordWithUnmatchedKeyFallsBackToBuiltinMic() {
        val orphan = btRecord.copy(name = "orphan-mic", product = "orphan")
        val sel = select(AudioRoute.BLUETOOTH, listOf(orphan, btPlay, builtinMic))
        assertSame(btPlay, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun bluetoothRecordOnlyLeftAfterPlaybackDisconnectYieldsNoSelection() {
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, btRecord, earpiece, speaker))
        assertNull(sel.output)
        assertNull(sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun staleBluetoothOutputIdSelectsFirstRemainingPairedDevice() {
        val alphaPlay = Dev("alpha-out", AudioDevice.Type.Bluetooth, play = true, record = false, product = "alpha")
        val alphaRecord = Dev("alpha-mic", AudioDevice.Type.Bluetooth, play = false, record = true, product = "alpha")
        val betaPlay = Dev("beta-out", AudioDevice.Type.Bluetooth, play = true, record = false, product = "beta")
        val betaRecord = Dev("beta-mic", AudioDevice.Type.Bluetooth, play = false, record = true, product = "beta")
        val disconnected = Dev("gone-out", AudioDevice.Type.Bluetooth, play = true, record = false, product = "gone")
        val devices = listOf(betaRecord, alphaPlay, alphaRecord, betaPlay, builtinMic)
        val sel = select(AudioRoute.BLUETOOTH, devices, disconnected)
        assertSame(alphaPlay, sel.output)
        assertSame(alphaRecord, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun headphonesWithSameKeyHeadsetRecordStillFallsBackToBuiltinMic() {
        val phones = headphones.copy(product = "wired")
        val sel = select(AudioRoute.WIRED_HEADSET, listOf(headsetRecord, phones, builtinMic, speaker))
        assertSame(phones, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun successiveDeviceListChangesDropStaleBluetoothAndRePairCapture() {
        val first = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, btPlay))
        assertSame(btPlay, first.output)
        assertSame(btRecord, first.input)
        assertTrue(first.inputMatchesRoute)

        // Playback device removed: its orphan SCO record entry alone selects nothing.
        val playbackGone = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord), first.output)
        assertNull(playbackGone.output)
        assertNull(playbackGone.input)
        assertFalse(playbackGone.inputMatchesRoute)

        // A new paired headset appears; the stale current id must not resurrect
        // the removed device, and capture pairs with the new device, not the orphan.
        val betaPlay = Dev("beta-out", AudioDevice.Type.Bluetooth, play = true, record = false, product = "beta")
        val betaRecord = Dev("beta-mic", AudioDevice.Type.Bluetooth, play = false, record = true, product = "beta")
        val replaced = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, betaPlay, betaRecord), first.output)
        assertSame(betaPlay, replaced.output)
        assertSame(betaRecord, replaced.input)
        assertTrue(replaced.inputMatchesRoute)

        // Paired mic removed: output stays, capture falls back to the builtin mic.
        val micGone = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, betaPlay), replaced.output)
        assertSame(betaPlay, micGone.output)
        assertSame(builtinMic, micGone.input)
        assertFalse(micGone.inputMatchesRoute)
    }
}
