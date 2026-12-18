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
        "decline", "hangup", "hasCall", "reconcileEnd", "getCallStats", "setMute", "setHold", "sendDtmf",
        "setAudioRoute", "availableRoutes", "currentRoute",
        "canRecordCall", "startRecording", "stopRecording",
        "mergeIntoConference", "removeParticipant", "canConference", // #59 capability
        "isLiveIncomingCall", // #55 live gate
    )

    private val callbacks = setOf(
        "onRegistrationChanged", "onIncomingCall", "onCallRinging", "onCallConnected",
        "onCallEnded", "onRemoteHoldChanged", "onSipLocalHoldChanged", "onCallEncryptionChanged",
        "onCallVideoStateChanged", "onAudioDevicesChanged", "onAudioRouteReported", "onSipLog",
        "onSipMessageReceived", "onSipMessageStateChanged",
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
    fun realEngineSurfaceIsExactlyThe34Operations() {
        // 34 original + isLiveIncomingCall (#55, merged) + canConference (#59) = 36.
        // (#57's canHold lands separately; merger recounts to 37 then.)
        assertEquals(36, operations.size)
        assertEquals(operations, names(SipEngine::class.java))
    }

    @Test
    fun realListenerSurfaceIsExactlyThe14Callbacks() {
        assertEquals(14, callbacks.size)
        assertEquals(callbacks, names(VoipEngineListener::class.java))
    }
}
