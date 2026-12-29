package org.evensteven.phone.sip.baresip

import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.VoipEngineListener
import org.junit.Assert.assertEquals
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
        "decline", "hangup", "hasCall", "owesHangup", "noteOwedHangup", // #1330 marker (query + push seam, default-off)
        "reconcileEnd", "getCallStats", "setMute", "setHold", "canHold", "sendDtmf",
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
        "reopenMicCapture", // #1564 microphone refused at the answer; Baresip keeps the default (unsupported)
        "onDnsServers", // #1241 DNS-servers push; Baresip decision below
        "refreshGate", // #1314 refresh gate - the only new public operation before #1330's marker pair; callUpdateOpen/hasReallyBrokenRegistrations stay private Linphone-engine internals behind it (Baresip keeps the default true)
        "headsetAudioUp", // #1477 late/lost headset notice link probe; Baresip keeps the default null (unknown)
        "retryHeadsetAudio", // #1477 one retry re-requests the link; Baresip keeps the default no-op
        "restorePhoneMicrophone", // #1477 headset refused the voice link; Baresip keeps the default no-op (no Bluetooth retry)
        "connectedCallHeadsetNotWatch", // #1477 watch exclusion; Baresip keeps the default false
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
        "onCallTransactionsIdle", // #1314 settle: transactions-idle signal
        "onIncomingCallRefusedBeforeNotify", // #1371 refused-before-notify report
        "onSipHoldNotEnded", // #1564 the engine's own short hold could not be ended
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
    fun realEngineSurfaceIsExactlyThe56Operations() {
        // 34 original operations + isLiveIncomingCall (#55) + canHold (#57) + canConference (#59)
        // + availableCaptureRoutes (#178 F12) + reinviteActiveRelayCalls/terminateRelayCallsOnFailure (#52/#53)
        // + canNativeRelay (#53) + setPcmTapSink/setPcmTapEnabled (#834 captions G1+G2)
        // + movePlayerOffBluetooth (#831) + setHangUpOnSilence + canUseVideo (#834)
        // + makeEmergencyCall = 47, plus onDnsServers (#1241) = 48,
        // plus headsetAudioUp/retryHeadsetAudio (#1477) = 50,
        // plus reopenMicCapture (#1564) = 51,
        // plus restorePhoneMicrophone (#1477 refused-link repair) = 52,
        // plus connectedCallHeadsetNotWatch (#1477 WATCHEXCLUDE) = 53,
        // plus refreshGate (#1314) and owesHangup/noteOwedHangup (#1330) = 56.
        //
        // onDnsServers is the one operation #1241 added to SipEngine (base..head
        // interface diff: exactly `fun onDnsServers(dns: List<String>) {}`, nothing
        // else added or removed). Linphone implements it for real via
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
        assertEquals(56, operations.size)
        assertEquals(operations, names(SipEngine::class.java))
    }

    @Test
    fun realListenerSurfaceIsExactlyThe23Callbacks() {
        // 14 original callbacks + onIncomingRejected (#49)
        // + onSipVideoUpgradeRejected (#532)
        // + onSipCameraNotWorking/onSipVideoDisplayError (media item b)
        // #1314 onCallTransactionsIdle and #1371 refusal/suppression callbacks,
        // plus #1564 onSipHoldNotEnded, bring the union to 23. Defaults remain
        // no-op where an adapter does not implement the callback.
        assertEquals(23, callbacks.size)
        assertEquals(callbacks, names(VoipEngineListener::class.java))
    }
}
