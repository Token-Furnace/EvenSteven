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
        "onDnsServers", // #1241 DNS-servers push; Baresip decision below
        "refreshGate", // #1314 refresh gate - the only new public operation before #1330's marker pair; callUpdateOpen/hasReallyBrokenRegistrations stay private Linphone-engine internals behind it (Baresip keeps the default true)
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
    fun realEngineSurfaceIsExactlyThe51Operations() {
        // 34 original operations + isLiveIncomingCall (#55) + canHold (#57) + canConference (#59)
        // + availableCaptureRoutes (#178 F12) + reinviteActiveRelayCalls/terminateRelayCallsOnFailure (#52/#53)
        // + canNativeRelay (#53) + setPcmTapSink/setPcmTapEnabled (#834 captions G1+G2)
        // + movePlayerOffBluetooth (#831) + setHangUpOnSilence + canUseVideo (#834)
        // + makeEmergencyCall = 47, + refreshGate (#1314) = 48, + owesHangup/noteOwedHangup (#1330) = 50,
        // + onDnsServers (#1241 main) = 51.
        // refreshGate was the only new public operation of #1314: callUpdateOpen and
        // hasReallyBrokenRegistrations stay private Linphone-engine internals behind
        // the gate, so the engine-neutral interface exposes just the gate contract
        // (false only while an in-dialog call update is unanswered and no line is
        // really broken); Baresip keeps the default true and never blocks a refresh.
        // #1330 marker (sip-net settle ask on #1330, agreed by silence): sip-core's
        // proposal has the 'owes a hang-up' marker on the SipEngine contract so it
        // exists ONCE - query owesHangup(key) default false, push seam
        // noteOwedHangup(key, owed) default no-op; PR #1325 checkRepair consumes the
        // query and excludes owesHangup(key) keys from the repair pass (they must
        // hang up first, never repaired or resumed). Both default-off so baresip
        // and the fakes keep today's behaviour; LinphoneEngine implements the
        // storage once behind the two overrides.
        // onDnsServers was added by main (#1241): Linphone implements it for real via
        // Core.setDnsServersApp (gated monOff, empty list keeps the previous set);
        // Baresip explicit unsupported no-op (no native API on its adapter surface).
        assertEquals(51, operations.size)
        assertEquals(operations, names(SipEngine::class.java))
    }

    @Test
    fun realListenerSurfaceIsExactlyThe22Callbacks() {
        // 14 original callbacks + onIncomingRejected (#49)
        // + onSipVideoUpgradeRejected (#532)
        // + onSipCameraNotWorking/onSipVideoDisplayError (media item b)
        // + onSipVideoUnavailable (#834)
        // + onCallTransactionsIdle (#1314 settle) + onIncomingCallRefusedBeforeNotify
        //   and onIncomingCallSuppressed (#1371) = 22. Both #1314 and #1371
        // callbacks default no-op; names() derives defaults via DefaultImpls.
        assertEquals(22, callbacks.size)
        assertEquals(callbacks, names(VoipEngineListener::class.java))
    }
}
