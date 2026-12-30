package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.model.AudioRoute

class SipAudioDevicePolicyTest {

    @Test fun phoneReadbackReplacesBluetoothConfirmationWithoutChangingTheRequest() {
        val report = SipAudioDevicePolicy.afterBluetoothRefusal(
            AudioDeviceKind.EARPIECE, AudioDeviceKind.MICROPHONE, false
        )
        assertEquals(AudioRoute.BLUETOOTH, report.requested)
        assertEquals(AudioRoute.EARPIECE, report.playback)
        assertEquals(AudioRoute.EARPIECE, report.capture)
    }

    @Test fun refusedHeadsetDoesNotInventAPhoneRouteOrConfirmDeadDevices() {
        val speaker = SipAudioDevicePolicy.afterBluetoothRefusal(
            AudioDeviceKind.SPEAKER, AudioDeviceKind.BLUETOOTH_SCO, false
        )
        assertEquals(AudioRoute.SPEAKER, speaker.playback)
        assertNull(speaker.capture)
        for (kind in listOf(null, AudioDeviceKind.BLUETOOTH, AudioDeviceKind.UNKNOWN)) {
            assertNull(SipAudioDevicePolicy.afterBluetoothRefusal(kind, null, false).playback)
        }
        val stuck = SipAudioDevicePolicy.afterBluetoothRefusal(
            AudioDeviceKind.EARPIECE, AudioDeviceKind.MICROPHONE, true
        )
        assertNull(stuck.playback)
        assertNull(stuck.capture)
    }

    /** Mirrors how liblinphone enumerates Android devices: one entry per (type, capability). */
    private data class Dev(val name: String, val type: AudioDeviceKind, val play: Boolean, val record: Boolean, val product: String = name.substringBeforeLast("-"))

    private fun select(
        route: AudioRoute,
        devices: List<Dev>,
        current: Dev? = null,
        headsetKey: (Dev) -> Pair<String, String> = { "test-driver" to it.product }
    ) =
        SipAudioDevicePolicy.select(route, devices, { it.type }, { it.play }, { it.record },
            { it.name }, headsetKey, current?.name)

    /** Mirrors the LinphoneEngine call site: types and presence from the selection only. */
    private fun describeRoute(
        route: AudioRoute,
        selection: SipAudioDevicePolicy.Selection<Dev>
    ) = SipAudioDevicePolicy.describe(
        route = route,
        outputType = selection.output?.type,
        inputType = selection.input?.type,
        inputMatchesRoute = selection.inputMatchesRoute,
        outputPresent = selection.output != null
    )

    private val builtinMic = Dev("builtin-mic", AudioDeviceKind.MICROPHONE, play = false, record = true)
    private val earpiece = Dev("earpiece", AudioDeviceKind.EARPIECE, play = true, record = false)
    private val speaker = Dev("speaker", AudioDeviceKind.SPEAKER, play = true, record = false)
    private val btRecord = Dev("bt-sco-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
    private val btPlay = Dev("bt-sco-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
    private val headsetRecord = Dev("wired-mic", AudioDeviceKind.WIRED_HEADSET, play = false, record = true)
    private val headsetPlay = Dev("wired-out", AudioDeviceKind.WIRED_HEADSET, play = true, record = false)
    private val headphones = Dev("headphones", AudioDeviceKind.WIRED_HEADPHONES, play = true, record = false)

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
        assertEquals(setOf(AudioDeviceKind.EARPIECE), SipAudioDevicePolicy.outputTypes(AudioRoute.EARPIECE))
        assertEquals(setOf(AudioDeviceKind.SPEAKER), SipAudioDevicePolicy.outputTypes(AudioRoute.SPEAKER))
        assertEquals(setOf(AudioDeviceKind.BLUETOOTH), SipAudioDevicePolicy.outputTypes(AudioRoute.BLUETOOTH))
        assertEquals(
            setOf(AudioDeviceKind.WIRED_HEADSET, AudioDeviceKind.WIRED_HEADPHONES),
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
        val play = Dev("bt-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
        val mic = Dev("bt-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "" to it.product }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun blankProductDoesNotPairBluetoothCapture() {
        val play = Dev("bt-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
        val mic = Dev("bt-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "test-driver" to "" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun whitespaceOnlyDriverOrProductDoesNotPair() {
        val play = Dev("bt-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
        val mic = Dev("bt-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "   " to "bt" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun keysAreNotTrimmedWhenMatching() {
        val play = Dev("bt-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
        val mic = Dev("bt-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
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
        val play = Dev("bt-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
        val mic = Dev("bt-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
        val devices = listOf(builtinMic, play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { d -> if (d.play) "driver" to "product" else "product" to "driver" }
        assertSame(play, sel.output)
        assertSame(builtinMic, sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun validFullDuplexBluetoothSelectsItself() {
        val full = Dev("bt-full", AudioDeviceKind.BLUETOOTH, play = true, record = true)
        val devices = listOf(builtinMic, full)
        val sel = select(AudioRoute.BLUETOOTH, devices)
        assertSame(full, sel.output)
        assertSame(full, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun fullDuplexBluetoothWorksWithBlankKey() {
        val full = Dev("bt-full", AudioDeviceKind.BLUETOOTH, play = true, record = true)
        val devices = listOf(builtinMic, full)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "" to "" }
        assertSame(full, sel.output)
        assertSame(full, sel.input)
        assertTrue(sel.inputMatchesRoute)
    }

    @Test
    fun invalidPairWithNoBuiltinMicLeavesInputNull() {
        val play = Dev("bt-out", AudioDeviceKind.BLUETOOTH, play = true, record = false)
        val mic = Dev("bt-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true)
        val devices = listOf(play, mic)
        val sel = select(AudioRoute.BLUETOOTH, devices) { "" to "bt" }
        assertSame(play, sel.output)
        assertNull(sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun absentFallbackOnWiredHeadset() {
        val play = Dev("wired-out", AudioDeviceKind.WIRED_HEADSET, play = true, record = false)
        val mic = Dev("wired-mic", AudioDeviceKind.WIRED_HEADSET, play = false, record = true)
        val devices = listOf(play, mic)
        val sel = select(AudioRoute.WIRED_HEADSET, devices) { "" to "wired" }
        assertSame(play, sel.output)
        assertNull(sel.input)
        assertFalse(sel.inputMatchesRoute)
    }

    @Test
    fun wiredFullDuplexHeadsetIsBothOutputAndInput() {
        val duplex = Dev("wired-duplex", AudioDeviceKind.WIRED_HEADSET, play = true, record = true, product = "wired-duplex")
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
        val alphaPlay = Dev("alpha-out", AudioDeviceKind.BLUETOOTH, play = true, record = false, product = "alpha")
        val alphaRecord = Dev("alpha-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true, product = "alpha")
        val betaPlay = Dev("beta-out", AudioDeviceKind.BLUETOOTH, play = true, record = false, product = "beta")
        val betaRecord = Dev("beta-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true, product = "beta")
        val disconnected = Dev("gone-out", AudioDeviceKind.BLUETOOTH, play = true, record = false, product = "gone")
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
        val betaPlay = Dev("beta-out", AudioDeviceKind.BLUETOOTH, play = true, record = false, product = "beta")
        val betaRecord = Dev("beta-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true, product = "beta")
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

    @Test
    fun bluetoothOutputWithBuiltinMicClassifiesAsMixed() {
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btPlay))
        val reported = SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, sel) { it.type }
        assertEquals(AudioRoute.BLUETOOTH, reported.playback)
        // Built-in Microphone has no AudioRoute of its own; EARPIECE is the route
        // inputTypes() pairs it with, so it is the capture classification here.
        assertEquals(AudioRoute.EARPIECE, reported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.MIXED, reported.state)

        val line = describeRoute(AudioRoute.BLUETOOTH, sel)
        assertTrue(line.contains("mixed"))
        assertTrue(line.contains("Bluetooth"))
        assertTrue(line.contains("Microphone"))
    }

    @Test
    fun routeClassesMapsClassificationForPublishingAndStaysCategoryOnly() {
        // Linphone publish site: Bluetooth playback with builtin-mic fallback.
        val mixed = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btPlay))
        val classes = SipAudioDevicePolicy.routeClasses(AudioRoute.BLUETOOTH, mixed) { it.type }
        assertEquals(AudioRoute.BLUETOOTH, classes.requested)
        assertEquals(AudioRoute.BLUETOOTH, classes.playback)
        assertEquals(AudioRoute.EARPIECE, classes.capture)

        // Baresip unavailable site: requested only, nothing confirmed.
        val unavailable = SipAudioDevicePolicy.unavailableRouteClasses(AudioRoute.BLUETOOTH)
        assertEquals(AudioRoute.BLUETOOTH, unavailable.requested)
        assertNull(unavailable.playback)
        assertNull(unavailable.capture)

        // Published values are route classes, never device names/products.
        assertFalse(classes.toString().contains(btPlay.name))
        assertFalse(classes.toString().contains(builtinMic.name))
    }

    @Test
    fun matchedPairsClassifyAsConfirmed() {
        val btSel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, btPlay))
        val btReported = SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, btSel) { it.type }
        assertEquals(AudioRoute.BLUETOOTH, btReported.playback)
        assertEquals(AudioRoute.BLUETOOTH, btReported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.CONFIRMED, btReported.state)
        val btLine = describeRoute(AudioRoute.BLUETOOTH, btSel)
        assertTrue(btLine.contains("matched"))
        assertTrue(btLine.contains("Bluetooth"))

        // For SPEAKER the builtin Microphone IS the route's capture device.
        val speakerSel = select(AudioRoute.SPEAKER, listOf(builtinMic, earpiece, speaker))
        val speakerReported = SipAudioDevicePolicy.classify(AudioRoute.SPEAKER, speakerSel) { it.type }
        assertEquals(AudioRoute.SPEAKER, speakerReported.playback)
        assertEquals(AudioRoute.SPEAKER, speakerReported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.CONFIRMED, speakerReported.state)
        val speakerLine = describeRoute(AudioRoute.SPEAKER, speakerSel)
        assertTrue(speakerLine.contains("matched"))
        assertTrue(speakerLine.contains("Speaker"))
        assertTrue(speakerLine.contains("Microphone"))
    }

    @Test
    fun noPlaybackDeviceClassifiesAsUnavailable() {
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker))
        assertNull(sel.output)
        val reported = SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, sel) { it.type }
        assertNull(reported.playback)
        assertNull(reported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.UNAVAILABLE, reported.state)

        val line = describeRoute(AudioRoute.BLUETOOTH, sel)
        assertTrue(line.contains("unavailable"))
        assertTrue(line.contains("is not available"))
        assertFalse(line.contains("matched"))
    }

    @Test
    fun disconnectAndRepairReclassifiesSelection() {
        val first = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, btPlay))
        assertEquals(
            SipAudioDevicePolicy.ReportedState.CONFIRMED,
            SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, first) { it.type }.state
        )

        // Playback removed: the orphan SCO record entry alone is unavailable.
        val playbackGone =
            select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord), first.output)
        val goneReported = SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, playbackGone) { it.type }
        assertNull(goneReported.playback)
        assertEquals(SipAudioDevicePolicy.ReportedState.UNAVAILABLE, goneReported.state)

        // A new paired headset appears; the stale current id must not resurrect
        // the removed device, and the pair is confirmed again.
        val betaPlay = Dev("beta-out", AudioDeviceKind.BLUETOOTH, play = true, record = false, product = "beta")
        val betaRecord = Dev("beta-mic", AudioDeviceKind.BLUETOOTH, play = false, record = true, product = "beta")
        val replaced =
            select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, betaPlay, betaRecord), first.output)
        val replacedReported = SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, replaced) { it.type }
        assertEquals(AudioRoute.BLUETOOTH, replacedReported.playback)
        assertEquals(AudioRoute.BLUETOOTH, replacedReported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.CONFIRMED, replacedReported.state)

        // Paired mic removed: output stays, capture falls back to the builtin mic.
        val micGone =
            select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker, btRecord, betaPlay), replaced.output)
        val micGoneReported = SipAudioDevicePolicy.classify(AudioRoute.BLUETOOTH, micGone) { it.type }
        assertEquals(AudioRoute.BLUETOOTH, micGoneReported.playback)
        assertEquals(AudioRoute.EARPIECE, micGoneReported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.MIXED, micGoneReported.state)
        assertTrue(describeRoute(AudioRoute.BLUETOOTH, micGone).contains("Microphone"))
    }

    @Test
    fun outputWithoutAnyCaptureDeviceClassifiesAsMixedWithNullCapture() {
        val sel = select(AudioRoute.SPEAKER, listOf(earpiece, speaker))
        assertSame(speaker, sel.output)
        assertNull(sel.input)
        val reported = SipAudioDevicePolicy.classify(AudioRoute.SPEAKER, sel) { it.type }
        assertEquals(AudioRoute.SPEAKER, reported.playback)
        assertNull(reported.capture)
        assertEquals(SipAudioDevicePolicy.ReportedState.MIXED, reported.state)

        val line = describeRoute(AudioRoute.SPEAKER, sel)
        assertTrue(line.contains("mixed"))
        assertTrue(line.contains("no capture device found"))
        assertTrue(line.contains("capture=null"))
    }

    @Test
    fun nullOutputSelectionFallsBackToTheDefaultPlaybackAndKeepsCapture() {
        val unavailable = select(AudioRoute.BLUETOOTH, listOf(builtinMic, earpiece, speaker))
        assertNull(unavailable.output)

        val fallback = SipAudioDevicePolicy.withFallbackOutput(unavailable, earpiece)
        assertSame(earpiece, fallback.output)
        assertSame(unavailable.input, fallback.input)
        assertEquals(unavailable.inputMatchesRoute, fallback.inputMatchesRoute)

        // No default playback available: the unavailable selection is returned unchanged.
        assertSame(unavailable, SipAudioDevicePolicy.withFallbackOutput(unavailable, null))

        // A capture decision is never changed by the playback fallback.
        val orphanCapture = SipAudioDevicePolicy.Selection<String>(null, "mic", inputMatchesRoute = false)
        val kept = SipAudioDevicePolicy.withFallbackOutput(orphanCapture, "speaker")
        assertSame("speaker", kept.output)
        assertSame("mic", kept.input)
        assertFalse(kept.inputMatchesRoute)
    }

    @Test
    fun existingOutputSelectionIsNotReplacedByTheDefaultPlayback() {
        val speakerSelection = select(AudioRoute.SPEAKER, listOf(builtinMic, speaker))
        assertSame(speaker, speakerSelection.output)
        assertSame(speakerSelection, SipAudioDevicePolicy.withFallbackOutput(speakerSelection, earpiece))
    }

    @Test
    fun describeLineContainsNoDeviceNamesOrProducts() {
        val secretPlay = btPlay.copy(name = "SECRET-DEVICE-9f27", product = "SECRET-PRODUCT-9f27")
        val sel = select(AudioRoute.BLUETOOTH, listOf(builtinMic, secretPlay))
        val line = describeRoute(AudioRoute.BLUETOOTH, sel)
        assertTrue(line.contains("Microphone"))
        assertFalse(line.contains(secretPlay.name))
        assertFalse(line.contains(secretPlay.product))
        assertFalse(line.contains(btPlay.name))
        assertFalse(line.contains(builtinMic.name))
        assertFalse(line.contains(builtinMic.product))
    }

    @Test
    fun describeUnavailableWithFallbackReportsFallbackOutput() {
        val line = SipAudioDevicePolicy.describe(
            route = AudioRoute.BLUETOOTH,
            outputType = AudioDeviceKind.SPEAKER,
            inputType = null,
            inputMatchesRoute = false,
            outputPresent = false,
        )
        assertTrue(line.contains("playback fell back to the core default output (Speaker)"))
        assertTrue(line.contains("state=UNAVAILABLE"))
    }

    @Test
    fun describeUnavailableWithoutFallbackKeepsRouteUnchanged() {
        val line = SipAudioDevicePolicy.describe(
            route = AudioRoute.BLUETOOTH,
            outputType = null,
            inputType = null,
            inputMatchesRoute = false,
            outputPresent = false,
        )
        assertTrue(line.contains("route unchanged"))
        assertTrue(line.contains("state=UNAVAILABLE"))
    }

    @Test
    fun everyAudioRouteYieldsOutputKindsOrDocumentedEmptyCase() {
        // Current behavior: every AudioRoute maps to a non-empty output kind set.
        // No route yields an empty set today; if that changes, document the empty case here.
        val expected = mapOf(
            AudioRoute.EARPIECE to setOf(AudioDeviceKind.EARPIECE),
            AudioRoute.SPEAKER to setOf(AudioDeviceKind.SPEAKER),
            AudioRoute.BLUETOOTH to setOf(AudioDeviceKind.BLUETOOTH),
            AudioRoute.WIRED_HEADSET to setOf(AudioDeviceKind.WIRED_HEADSET, AudioDeviceKind.WIRED_HEADPHONES)
        )
        AudioRoute.values().forEach { route ->
            val kinds = SipAudioDevicePolicy.outputTypes(route)
            assertTrue("route $route should have output kinds", kinds.isNotEmpty())
            assertEquals("route $route output kinds", expected[route], kinds)
        }
    }

    @Test
    fun outputAndInputKindsAreTotalOverAllAudioRoutes() {
        // Totality guard: every enum route is handled (Kotlin when on enum is exhaustive).
        // Also pins that inputTypes is total for every route.
        val seen = mutableSetOf<AudioRoute>()
        for (route in AudioRoute.values()) {
            val out = SipAudioDevicePolicy.outputTypes(route)
            val inp = SipAudioDevicePolicy.inputTypes(route)
            assertTrue("output kinds non-empty for $route", out.isNotEmpty())
            assertTrue("input kinds non-empty for $route", inp.isNotEmpty())
            seen += route
        }
        assertEquals(AudioRoute.values().toSet(), seen)
    }
    // BT-SCO silent-call guard (device defect): a non-Bluetooth request
    // must release a stuck BT communication device; if it stays stuck,
    // nothing may be reported confirmed.

    @Test
    fun shouldReleaseBluetoothCommDevice_onlyForNonBluetoothWhenCommIsBluetooth() {
        assertTrue(SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(AudioRoute.EARPIECE, true))
        assertTrue(SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(AudioRoute.SPEAKER, true))
        assertFalse(SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(AudioRoute.BLUETOOTH, true))
        assertFalse(SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(AudioRoute.EARPIECE, false))
        assertFalse(SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(AudioRoute.BLUETOOTH, false))
    }

    @Test
    fun effectiveRouteClasses_stuckBluetoothCommDeviceReportsNothingConfirmed() {
        val confirmed = SipAudioDevicePolicy.routeClasses(
            AudioRoute.EARPIECE,
            select(AudioRoute.EARPIECE, listOf(builtinMic, earpiece, speaker)),
            { it.type }
        )
        assertEquals(AudioRoute.EARPIECE, confirmed.playback)
        val honest = SipAudioDevicePolicy.effectiveRouteClasses(confirmed, commDeviceStillBluetooth = true)
        assertEquals(AudioRoute.EARPIECE, honest.requested)
        assertNull(honest.playback)
        assertNull(honest.capture)
        // Released (or never BT): classes pass through untouched.
        assertEquals(confirmed, SipAudioDevicePolicy.effectiveRouteClasses(confirmed, false))
    }

}
