package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 Bluetooth preselect wiring pins (source-order style of
 * BluetoothRouteReacquireWiringTest / BluetoothRouteCallStartWiringTest).
 *
 * Defect: with a headset connected, the SDK opened both audio streams on
 * phone devices at Connected/StreamsRunning; the Bluetooth route only
 * arrived afterwards via the post-ACTIVE Telecom echo, so the streams
 * closed and reopened on Bluetooth (~0.6s lost uplink, churn). The fix
 * preselects Bluetooth while dialling (makeCall, before the first media
 * state can dispatch) and on incoming answer (before
 * acceptWithParams), gated on a listed Bluetooth playback device and on
 * BLUETOOTH_CONNECT, and never for lab-fed calls. These pins fail loudly
 * if either preselect call, its gates, or its ordering is removed.
 * Device proof (streams open once on BT, no loudspeaker ringback) is
 * owed on the S20 HFP rig — see the PR body.
 */
class BluetoothPreselectWiringTest {

    private val engine: String = listOf(
        // #22: LinphoneEngine lives in :engine-linphone now.
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    private val preselectFn: String by lazy {
        body(
            engine,
            "private fun preselectBluetoothDevices(key: String, call: Call): Boolean {",
            "\n    private fun applyAudioRoute("
        )
    }

    @Test
    fun preselect_gatedOnPermissionAndListedBluetoothDeviceBeforeApply() {
        assertBefore(
            preselectFn,
            "bluetoothConnectGrantedForReassert()",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "preselect must re-check BLUETOOTH_CONNECT before applying"
        )
        assertBefore(
            preselectFn,
            "selectAudioDevices(AudioRoute.BLUETOOTH",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "preselect must look for a listed Bluetooth device before applying"
        )
        assertTrue(
            "preselect must reload+reselect once while SCO is still opening",
            preselectFn.contains("core.reloadSoundDevices()")
        )
        assertTrue(
            "preselect must bail when no Bluetooth playback device is listed (no fallback/release mid-dial)",
            preselectFn.contains("if (selection.output == null) return")
        )
        assertTrue(
            "preselect must apply Bluetooth exactly once, non-retryable",
            preselectFn.contains("applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)")
        )
    }

    @Test
    fun preselect_outgoingRunsAfterLabAudioBeforeFirstMediaState() {
        val makeCallFn = body(
            engine,
            "override fun makeCall(",
            "\n    private fun Call.State.isTerminal()"
        )
        assertTrue(
            "makeCall must capture the lab-audio decision",
            makeCallFn.contains("val labActive = labAudioBegin(")
        )
        assertBefore(
            makeCallFn,
            "labAudioBegin(key, accountId, incoming = false",
            "preselectBluetoothDevices(key, call)",
            "preselect must run after the lab-audio decision in the pre-media window"
        )
        assertTrue(
            "preselect must be skipped for lab-fed calls",
            makeCallFn.contains("if (!labActive) preselectBluetoothDevices(key, call)")
        )
    }

    @Test
    fun preselect_dialAssertsCommDeviceBeforeInvite() {
        // #831 defect 3: at INVITE time no SCO device is listed yet (link
        // down -> A2DP/UNKNOWN kind), so the gate above alone skips every
        // instantly answered call. The comm device must be asserted
        // BEFORE the INVITE goes out so SCO is opening by preselect time.
        val makeCallFn = body(
            engine,
            "override fun makeCall(",
            "\n    private fun Call.State.isTerminal()"
        )
        assertBefore(
            makeCallFn,
            "preselectCommDeviceForDial()",
            "core.inviteAddressWithParams(address, params)",
            "SCO must be asserted before the INVITE is sent (dialling rung)"
        )
        assertTrue(
            "pre-invite assert must be skipped for lab-configured accounts",
            makeCallFn.contains(
                "val assertedForDial = LabAudioRegistry.configFor(accountId) == null &&\n            preselectCommDeviceForDial()"
            )
        )
        assertBefore(
            preselectFn,
            "reassertBluetoothCommunicationDevice()",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "preselect must start SCO on a listing miss before applying"
        )
        // On-miss path must reload+reselect a second time after the
        // assert (the first reload alone cannot list a SCO device that
        // does not exist yet): two reloads inside preselectBluetoothDevices.
        val reloads = preselectFn.split("core.reloadSoundDevices()").size - 1
        assertTrue(
            "preselect must reload+reselect again after the on-miss assert (found $reloads)",
            reloads >= 2
        )
    }

    @Test
    fun preselect_connectedRetryWhenNeverApplied() {
        // Answer-before-link-up rung: if the dial/answer-time preselect
        // skipped (SCO not listed yet), retry once at Connected — the SDK
        // notifies Connected before rendering StreamsRunning in the same
        // turn, so the retry can still beat the stream open. Gated on
        // cycle NEVER (preselect never landed) and not lab-fed.
        val connectedFn = body(
            engine,
            "Call.State.Connected, Call.State.StreamsRunning -> {",
            "\n            Call.State.UpdatedByRemote"
        )
        assertTrue(
            "retry must only fire when preselect never applied",
            connectedFn.contains(
                "bluetoothCycle(key) == BluetoothAudioRoutePolicy.Cycle.NEVER"
            )
        )
        assertTrue(
            "retry must fire on Connected only (StreamsRunning is post-render, too late)",
            connectedFn.contains("state == Call.State.Connected && labAudioKey == null &&")
        )
        assertBefore(
            connectedFn,
            "preselectBluetoothDevices(key, call)",
            "emitEncryptionState(",
            "Connected retry must run before the settled-state handling renders streams"
        )
    }

    @Test
    fun audioGate_heldAtInviteAndAnswerUntilBluetoothReady() {
        // #831 defect 3 (claude A): wanted-but-not-ready Bluetooth keeps
        // audio out of the initial offer/answer so the SDK cannot open
        // the earpiece first; the poller enables it on BT-ready/limit.
        val makeCallFn = body(
            engine,
            "override fun makeCall(",
            "\n    private fun Call.State.isTerminal()"
        )
        assertFalse(
            "the offer must keep audio (normal SDP; the hold is local-only, no re-INVITE)",
            makeCallFn.contains("params.isAudioEnabled = false")
        )
        assertTrue(
            "local media must be held after the post-invite preselect miss",
            makeCallFn.contains(
                "if (BluetoothAudioRoutePolicy.shouldHoldAudioForBluetooth(\n                btWantedForDial, bluetoothAudioConnectedNow()\n            )\n        ) {\n            holdLocalMedia(key)\n            scheduleBluetoothAudioGate(key, call)"
            )
        )
        val answerFn = body(
            engine,
            "override fun answer(key: String, withVideo: Boolean) {",
            "\n    override fun setVideoWindows("
        )
        assertFalse(
            "the answer must keep audio in the offer (local hold only, no re-INVITE)",
            answerFn.contains("params.isAudioEnabled = !holdAudio")
        )
        assertBefore(
            answerFn,
            "holdLocalMedia(key)",
            "call.acceptWithParams(params)",
            "the local hold must arm before accept opens the streams (answer-before-link rung)"
        )
        assertTrue(
            "the gate poller must arm after a gated accept",
            answerFn.contains("if (holdAudio) scheduleBluetoothAudioGate(key, call)")
        )
    }

    @Test
    fun audioGate_readyNeedsScoConnectedPastMargin() {
        // #831 defect 3 (s20-coord device proof, 605e64af): comm-device
        // and SDK stream events report Bluetooth up to ~2 s before SCO
        // connects — neither is proof the hardware moved. The poller
        // must release only via isBluetoothAudioReady on an actually
        // connected SCO sustained past the margin; a Bluetooth stream
        // event alone must never release the hold.
        val gateFn = body(
            engine,
            "private fun scheduleBluetoothAudioGate(key: String, call: Call) {",
            "\n    private fun cancelBluetoothAudioGate("
        )
        assertTrue(
            "ready must go through the SCO-connected-past-margin policy",
            gateFn.contains("BluetoothAudioRoutePolicy.isBluetoothAudioReady(")
        )
        assertTrue(
            "the poller must sample SCO-connected state",
            gateFn.contains("bluetoothAudioConnectedNow()")
        )
        assertTrue(
            "the connected signal must come from the headset profile (STATE_AUDIO_CONNECTED)",
            engine.contains("isAudioConnected")
        )
        assertTrue(
            "proxy-requested must come from getProfileProxy's return (false = retry next sample)",
            engine.contains("bluetoothHeadsetProxyRequested = adapter.getProfileProxy(")
        )
        assertTrue(
            "profile disconnect must clear the proxy and allow re-request",
            engine.contains(
                "bluetoothHeadsetProxy = null\n                            bluetoothHeadsetProxyRequested = false"
            )
        )
        assertFalse(
            "device listings must not be the connected proof (they list while CONNECTING, S20-proven)",
            engine.contains("GET_DEVICES_OUTPUTS")
        )
        assertTrue(
            "every armed hold must log its start",
            engine.contains("audio hold started")
        )
        assertTrue(
            "every release must log reason + SCO-connected time",
            engine.contains("audio hold released")
        )
        assertTrue(
            "ready must require the comm device reading Bluetooth",
            gateFn.contains("commDeviceIsBluetooth = bluetoothCommDeviceActive()")
        )
        assertTrue(
            "ready must require the Bluetooth cycle latched",
            gateFn.contains("BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH")
        )
        assertFalse(
            "a Bluetooth stream event must not be the release proof anymore",
            gateFn.contains("bluetoothStreamSeenByKey")
        )
    }

    @Test
    fun holdWanted_pre31UsesProfileConnectedNotUnconditionalTrue() {
        // #831-followup (Codex review): pre-API31 bluetoothScoDeviceAvailable
        // returns true unconditionally (no comm-device listing exists),
        // which armed a pointless 1.5s hold on headset-less API 26-30
        // calls. Hold-wanted must use the profile-connected signal
        // pre-31 instead; the dial/assert paths keep their behaviour.
        assertTrue(
            "the hold-available helper must exist",
            engine.contains("private fun scoDeviceAvailableForHold(): Boolean")
        )
        assertTrue(
            "pre-31 hold-wanted must read headset-profile connected devices",
            engine.contains("proxy.connectedDevices.isNotEmpty()")
        )
        val holdAvailableFn = body(
            engine,
            "private fun scoDeviceAvailableForHold(): Boolean =",
            "\n    /**\n     * #831 defect 3: the cached BluetoothHeadset profile proxy,"
        )
        assertTrue(
            "the hold helper must branch on API level (listing only on 31+)",
            holdAvailableFn.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.S")
        )
        assertTrue(
            "the pre-31 branch must use the profile-connected signal",
            holdAvailableFn.contains("bluetoothHeadsetProfileConnected()")
        )
        val makeCallFn = body(
            engine,
            "override fun makeCall(",
            "\n    private fun Call.State.isTerminal()"
        )
        assertTrue(
            "dial hold-wanted must use the hold-specific availability signal",
            makeCallFn.contains("scoDeviceAvailable = scoDeviceAvailableForHold()")
        )
        val answerFn = body(
            engine,
            "override fun answer(key: String, withVideo: Boolean) {",
            "\n    override fun setVideoWindows("
        )
        assertTrue(
            "answer hold-wanted must use the hold-specific availability signal",
            answerFn.contains("scoDeviceAvailable = scoDeviceAvailableForHold()")
        )
    }

    @Test
    fun audioGate_incomingWantedSampledBeforePreselect() {
        // #831 defect 3 (incoming): if "wanted" is read after preselect,
        // a comm device preselect flipped to Bluetooth (before SCO
        // connects) wrongly skips the hold. Wanted must sample first.
        val answerFn = body(
            engine,
            "override fun answer(key: String, withVideo: Boolean) {",
            "\n    override fun setVideoWindows("
        )
        assertBefore(
            answerFn,
            "val btWantedAtAnswer =",
            "preselectBluetoothDevices(key, call)",
            "incoming Bluetooth-wanted must be sampled before preselect runs"
        )
        assertTrue(
            "incoming wanted must use the permission+device rule",
            answerFn.contains("BluetoothAudioRoutePolicy.bluetoothWantedForHold(")
        )
    }

    @Test
    fun preselect_incomingRunsBeforeAcceptWithParams() {
        val answerFn = body(
            engine,
            "override fun answer(key: String, withVideo: Boolean) {",
            "\n    override fun setVideoWindows("
        )
        assertTrue(
            "answer must capture the lab-audio decision",
            answerFn.contains("val labActive = labAudioBegin(")
        )
        assertBefore(
            answerFn,
            "preselectBluetoothDevices(key, call)",
            "call.acceptWithParams(params)",
            "preselect must run before accept opens the streams"
        )
        assertTrue(
            "preselect must be skipped for lab-fed calls",
            answerFn.contains("if (!labActive) preselectBluetoothDevices(key, call)")
        )
    }
}
