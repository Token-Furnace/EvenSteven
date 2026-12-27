package org.evensteven.phone.sip.baresip

import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.VoipEngineListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Proves the adapter is written against the real EvenSteven interfaces, not
 * parallel types: exact method sets, no extras, and a real subtype check.
 */
class RealInterfaceConformanceTest {

    private val operations = setOf(
        "getAudioCodecs", "applyAudioCodecPreferences", "sendSipMessage", "syncAccounts",
        "refreshRegistrations", "onAppForeground", "onNetworkAvailable", "onPushWake",
        "removeAll", "shutdown", "makeCall", "answer", "setVideoWindows", "setVideoEnabled",
        "respondToRemoteVideoUpgrade", "switchCamera", "canSwitchCamera", "verifyZrtpSas",
        "decline", "hangup", "hasCall", "reconcileEnd", "getCallStats", "setMute", "setHold", "canHold", "sendDtmf",
        "setAudioRoute", "availableRoutes", "availableCaptureRoutes", "currentRoute",
        "canRecordCall", "startRecording", "stopRecording",
        "mergeIntoConference", "removeParticipant", "canConference", // #59 capability
        "isLiveIncomingCall", // #55 live gate
        "reinviteActiveRelayCalls", "terminateRelayCallsOnFailure", // #52/#53 SOCKS+TURN relay lifecycle
        "canNativeRelay", // #53 engine-level relay capability
        "setPcmTapSink", // #834 G1 PCM tap attach/detach
        "setPcmTapEnabled", // #834 G2 PCM tap engine-level enable
        "movePlayerOffBluetooth", // #831 first half of leaving Bluetooth; Baresip keeps the default (one step)
        "setHangUpOnSilence", // off during an emergency call; Baresip never ends a silent call itself
        "canUseVideo", // #834 whether video can run on hardware here
        "makeEmergencyCall", // emergency call with the user's unencrypted/path-skip choices
        "onDnsServers", // #1241 DNS-servers push; Baresip decision below
        "setRecordingWiringEnabled", // #1385 consent-safe wiring arm; interface default no-op
        "armedRecordingPath", // #1385 armed recording path lookup; interface default no-op
    )

    private val callbacks = setOf(
        "onRegistrationChanged", "onIncomingCall", "onCallRinging", "onCallConnected",
        "onCallEnded", "onRemoteHoldChanged", "onSipLocalHoldChanged", "onCallEncryptionChanged",
        "onCallVideoStateChanged", "onAudioDevicesChanged", "onAudioRouteReported", "onSipLog",
        "onSipMessageReceived", "onSipMessageStateChanged",
        "onIncomingRejected", // #49 visible refusal
        "onSipVideoUpgradeRejected", // #532 upgrade-rejection surfacing
        "onSipCameraNotWorking", "onSipVideoDisplayError", // media item (b)
        "onSipVideoUnavailable", // #834 audio only, with the reason
        "onIncomingCallRefusedBeforeNotify", // #1371 refused-before-notify report
        "onIncomingCallSuppressed", // #1371 suppressed second call kept as missed
    )

    private fun names(type: Class<*>): Set<String> {
        val objectMethods = setOf(
            "equals", "hashCode", "toString", "getClass", "notify", "notifyAll", "wait",
        )
        fun usable(name: String) =
            name != "<clinit>" && name !in objectMethods && !name.endsWith("\$default")
        val direct = type.methods
            .filter { !it.isSynthetic && usable(it.name) }
            .map { it.name }
        val defaults = runCatching {
            Class.forName(type.name + "\$DefaultImpls").methods
                .filter { !it.isSynthetic && usable(it.name) }
                .map { it.name }
        }.getOrDefault(emptyList())
        return (direct + defaults).toSet()
    }

    @Test
    fun adapterImplementsTheRealSipEngine() {
        assertTrue(SipEngine::class.java.isAssignableFrom(BaresipSipEngine::class.java))
    }

    @Test
    fun realEngineSurfaceIsExactlyThe50Operations() {
        // 34 original operations + isLiveIncomingCall (#55) + canHold (#57) + canConference (#59)
        // + availableCaptureRoutes (#178 F12) + reinviteActiveRelayCalls/terminateRelayCallsOnFailure (#52/#53)
        // + canNativeRelay (#53) + setPcmTapSink/setPcmTapEnabled (#834 captions G1+G2)
        // + movePlayerOffBluetooth (#831) + setHangUpOnSilence + canUseVideo (#834)
        // + makeEmergencyCall = 47, plus onDnsServers (#1241, main) = 48,
        // plus setRecordingWiringEnabled/armedRecordingPath (#1385, default no-ops) = 50.
        //
        // onDnsServers was added by main (base..head interface diff: exactly
        // `fun onDnsServers(dns: List<String>) {}`, nothing else added or
        // removed). Linphone implements it for real via
        // Core.setDnsServersApp (gated monOff, empty list keeps the previous set).
        //
        // Baresip decision: explicit unsupported no-op in BaresipSipEngine, on
        // purpose — no DNS-servers API exists on its adapter surface (no
        // BaresipNativePort operation, no JNI-bridge external symbol, no pinned
        // shim JNI export) to pass servers through natively, and baresip DNS
        // already rides the Android system resolver (shim forces
        // net.use_getaddrinfo=true, libre A/AAAA -> query_getaddrinfo) which link
        // changes update themselves; libre's empty nameserver list on Android is
        // only consulted by SRV/NAPTR for port-less accounts, which always carry
        // explicit ports here. The override documents "not supported" instead of
        // silently inheriting the interface default.
        //
        // #1385's two operations are interface defaults with no-op bodies
        // (`= Unit` / `= null`); BaresipSipEngine must not override them, so the
        // pinned adapter keeps today's behaviour and the coordinator arms per
        // call (see recordingWiringOperationsAreDefaultNoOps below).
        assertEquals(50, operations.size)
        assertEquals(operations, names(SipEngine::class.java))
    }

    @Test
    fun recordingWiringOperationsAreDefaultNoOps() {
        // #1385 explicit conformance + default no-op checks: both operations are
        // in the exact SipEngine surface above, and a real BaresipSipEngine
        // inherits the interface defaults (no wiring logic), so arming is a
        // no-op and the armed path stays null until an engine implements it.
        val engine = BaresipSipEngine(FakeBaresipPort(), RecordingVoipListener())
        engine.setRecordingWiringEnabled(true)
        assertNull(
            "default armedRecordingPath must be null after arming",
            engine.armedRecordingPath("k-call-1385"),
        )
        engine.setRecordingWiringEnabled(false)
        assertNull(
            "default armedRecordingPath must stay null after disarming",
            engine.armedRecordingPath("k-call-1385"),
        )
        assertTrue("setRecordingWiringEnabled" in operations)
        assertTrue("armedRecordingPath" in operations)
    }

    @Test
    fun realListenerSurfaceIsExactlyThe21Callbacks() {
        // 14 original callbacks + onIncomingRejected (#49)
        // + onSipVideoUpgradeRejected (#532)
        // + onSipCameraNotWorking/onSipVideoDisplayError (media item b)
        // + onSipVideoUnavailable (#834) + onIncomingCallRefusedBeforeNotify (#1371)
        // + onIncomingCallSuppressed (#1371) = 21.
        // Both new callbacks default no-op: DefaultImpls coverage keeps the
        // forwarding/default behavior exercised (names() derives defaults).
        assertEquals(21, callbacks.size)
        assertEquals(callbacks, names(VoipEngineListener::class.java))
    }
}
