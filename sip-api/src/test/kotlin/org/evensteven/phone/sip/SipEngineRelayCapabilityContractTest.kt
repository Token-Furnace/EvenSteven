package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.TurnRelayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Issue #53 relay-capability contract, sip-api seat.
 *
 * Pins the engine-neutral default and its independence from the relay
 * enforcement below the engines:
 *  - a minimal engine inherits FALSE (same fail-closed shape as canHold);
 *  - standalone RELAY_ONLY stays refused for a false answer;
 *  - the SOCKS5+TURN plugin path stays admitted for the same false answer.
 *
 * The last two pin that adding the query changes no relay behavior: the
 * plugin path is enforced below every engine by [SocksTurnRelayPolicy] and
 * is not gated on the engine capability.
 */
class SipEngineRelayCapabilityContractTest {

    /**
     * Minimal engine under the interface defaults. Only the inherited
     * capability answers are exercised; every abstract member is unused.
     */
    private class MinimalEngine : SipEngine {
        override fun getAudioCodecs(): List<AudioCodecInfo> = error("unused: getAudioCodecs")
        override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) =
            error("unused: applyAudioCodecPreferences")
        override fun sendSipMessage(accountId: String, target: String, body: String): String? =
            error("unused: sendSipMessage")
        override fun syncAccounts(list: List<SipAccount>) = error("unused: syncAccounts")
        override fun refreshRegistrations() = error("unused: refreshRegistrations")
        override fun onAppForeground() = error("unused: onAppForeground")
        override fun onNetworkAvailable() = error("unused: onNetworkAvailable")
        override fun onPushWake() = error("unused: onPushWake")
        override fun removeAll() = error("unused: removeAll")
        override fun makeCall(
            accountId: String,
            target: String,
            withVideo: Boolean,
            onCreated: (String) -> Unit,
        ): String? = error("unused: makeCall")
        override fun answer(key: String, withVideo: Boolean) = error("unused: answer")
        override fun setVideoWindows(remoteView: Any?, previewView: Any?) = error("unused: setVideoWindows")
        override fun setVideoEnabled(key: String, enabled: Boolean) = error("unused: setVideoEnabled")
        override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) =
            error("unused: respondToRemoteVideoUpgrade")
        override fun switchCamera(): Boolean = error("unused: switchCamera")
        override fun canSwitchCamera(): Boolean = error("unused: canSwitchCamera")
        override fun verifyZrtpSas(key: String, verified: Boolean) = error("unused: verifyZrtpSas")
        override fun decline(key: String, busy: Boolean): Boolean = error("unused: decline")
        override fun hangup(key: String): Boolean = error("unused: hangup")
        override fun hasCall(key: String): Boolean = error("unused: hasCall")
        override fun getCallStats(key: String): SipCallStatsSnapshot? = error("unused: getCallStats")
        override fun setMute(muted: Boolean) = error("unused: setMute")
        override fun setHold(key: String, hold: Boolean): Boolean = error("unused: setHold")
        override fun sendDtmf(key: String, digit: Char): Boolean = error("unused: sendDtmf")
        override fun setAudioRoute(key: String?, route: AudioRoute) = error("unused: setAudioRoute")
        override fun availableRoutes(): Set<AudioRoute> = error("unused: availableRoutes")
        override fun currentRoute(key: String?): AudioRoute? = error("unused: currentRoute")
    }

    private fun relayAccount(proxyType: SignalingProxyType) = SipAccount(
        id = "acc-53",
        displayName = "Relay",
        username = "alice",
        password = "sip-password",
        domain = "registrar.example",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        signalingProxyType = proxyType,
        signalingProxyHost = if (proxyType == SignalingProxyType.SOCKS5) "socks.example" else "",
        signalingProxyPort = if (proxyType == SignalingProxyType.SOCKS5) 443 else null,
        signalingProxyUsername = if (proxyType == SignalingProxyType.SOCKS5) "socks-user" else "",
        signalingProxyPassword = if (proxyType == SignalingProxyType.SOCKS5) "proxy-secret" else "",
        signalingProxyAuthRequired = proxyType == SignalingProxyType.SOCKS5,
        signalingProxyTls = true,
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        turnRelayHost = "turn.example",
        turnRelayPort = 443,
        turnRelayUsername = "turn-user",
        turnRelayPassword = "turn-secret",
        turnRelayRealm = "turn.example",
        turnRelayTransport = TurnRelayTransport.TLS,
    )

    @Test
    fun minimalEngineDoesNotClaimNativeRelay() {
        assertFalse(MinimalEngine().canNativeRelay())
    }

    @Test
    fun falseNativeRelayKeepsStandaloneRelayOnlyRefused() {
        val engine = MinimalEngine()
        val acc = relayAccount(SignalingProxyType.NONE)
        val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
        val refused = SocksTurnRelayPolicy.admit(
            account = acc,
            route = route,
            nativeTurnRelayCapable = engine.canNativeRelay(),
            socksRelayProvider = { 5001 },
            socksTurnRelayProvider = { 5123 },
        ) as SocksTurnRelayPolicy.Admission.Refused
        assertEquals(SocksTurnRelayPolicy.RefusalKind.MEDIA_RELAY_UNAVAILABLE, refused.kind)
        assertEquals(setOf("mediaRelayPolicy"), refused.fields)
    }

    @Test
    fun falseNativeRelayDoesNotDisableTheSocksTurnPluginPath() {
        val engine = MinimalEngine()
        val acc = relayAccount(SignalingProxyType.SOCKS5)
        val route = SignalingRoute.resolve(acc) as SignalingRoute.Spec
        val admitted = SocksTurnRelayPolicy.admit(
            account = acc,
            route = route,
            nativeTurnRelayCapable = engine.canNativeRelay(),
            socksRelayProvider = { 5001 },
            socksTurnRelayProvider = { 5123 },
        ) as SocksTurnRelayPolicy.Admission.SocksTurnPlugin
        assertEquals(5123, admitted.loopbackPort)
    }
}
