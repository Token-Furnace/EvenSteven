package org.evensteven.phone.sip

import java.io.File
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.TurnRelayTransport
import org.evensteven.phone.sip.baresip.BaresipSipEngine
import org.evensteven.phone.sip.baresip.FakeBaresipPort
import org.evensteven.phone.sip.baresip.RecordingVoipListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared engine-neutral SOCKS5+TURN contract verification across BOTH
 * `LinphoneEngine` and `BaresipSipEngine` (issues #52/#53).
 *
 * Host JVM tests cannot load native `liblinphone.so`, so this suite:
 * 1. Drives the exact shared [SocksTurnRelayPolicy] (as called by
 *    `LinphoneEngine` with `nativeTurnRelayCapable = false`) side-by-side
 *    with a live [BaresipSipEngine] + [FakeBaresipPort] across identical
 *    account inputs, proving zero divergence in admission/refusal/key-matching.
 * 2. Pins `LinphoneEngine.kt`, `EvenStevenApp.kt`, `UnifiedCallCoordinator.kt`,
 *    and `EmbeddedTailscaleManager.kt` source invariants (following the
 *    `EngineSwitchSynchronizationTest` precedent): STUN/ICE explicitly disabled
 *    on SOCKS+TURN plugin accounts, no Core-global `setForcedIceRelayEnabled`,
 *    identical provider injection into both engines, network-change re-INVITE,
 *    fail-closed TURN failure termination, and zero secret logging.
 */
class LinphoneSocksTurnContractTest {

    private fun readRepoFile(relativePath: String): String = listOf(
        File(relativePath),
        File("app/$relativePath"),
    ).first { it.exists() }.readText()

    private fun sampleSocksTurnAccount(
        id: String = "acc-shared-1",
        transport: SipTransport = SipTransport.TLS,
        proxyType: SignalingProxyType = SignalingProxyType.SOCKS5,
        policy: MediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        turnHost: String = "turn-sentinel.example",
        turnPort: Int? = 443,
    ) = SipAccount(
        id = id,
        displayName = "Shared",
        username = "alice",
        password = "SIP_PASSWORD_SENTINEL",
        domain = "registrar-sentinel.example",
        port = 5061,
        transport = transport,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        signalingProxyType = proxyType,
        signalingProxyHost = "socks-sentinel.example",
        signalingProxyPort = 443,
        signalingProxyUsername = "SOCKS_USER_SENTINEL",
        signalingProxyPassword = "SOCKS_PASS_SENTINEL",
        signalingProxyAuthRequired = true,
        signalingProxyTls = true,
        mediaRelayPolicy = policy,
        turnRelayHost = turnHost,
        turnRelayPort = turnPort,
        turnRelayUsername = "TURN_USER_SENTINEL",
        turnRelayPassword = "TURN_PASS_SENTINEL",
        turnRelayRealm = "turn.example",
        turnRelayTransport = TurnRelayTransport.TLS,
    )

    @Test
    fun bothEnginesEnforceIdenticalAdmissionAndRefusalMatrix() {
        data class Case(
            val name: String,
            val account: SipAccount,
            val pluginPort: Int?,
            val expectAdmitted: Boolean,
            val expectProviderCalled: Boolean,
        )

        val cases = listOf(
            Case("valid SOCKS+TURN", sampleSocksTurnAccount(), 5123, true, true),
            Case("plain RTP is the user's choice (#50)", sampleSocksTurnAccount().copy(mediaEncryption = SipMediaEncryption.NONE, mediaEncryptionMandatory = false), 5123, true, true),
            Case("blank TURN host refuses before provider", sampleSocksTurnAccount(turnHost = ""), 5123, false, false),
            Case("invalid TURN port refuses before provider", sampleSocksTurnAccount(turnPort = 0), 5123, false, false),
            Case("missing plugin refuses fail-closed", sampleSocksTurnAccount(), null, false, true),
            Case("non-TLS SOCKS+TURN refuses before provider", sampleSocksTurnAccount(transport = SipTransport.UDP), 5123, false, false),
            Case("RELAY_ONLY without SOCKS5 refuses fail-closed", sampleSocksTurnAccount(proxyType = SignalingProxyType.NONE), 5123, false, false),
        )

        for (c in cases) {
            val route = SignalingRoute.resolve(c.account) as SignalingRoute.Spec
            var linphoneProviderCalls = 0
            val linphoneAdmission = SocksTurnRelayPolicy.admit(
                account = c.account,
                route = route,
                nativeTurnRelayCapable = false,
                socksRelayProvider = { null },
                socksTurnRelayProvider = { linphoneProviderCalls++; c.pluginPort },
            )

            val port = FakeBaresipPort().apply {
                caps = caps.copy(turnRelay = false, socks5 = false)
            }
            val listener = RecordingVoipListener()
            var baresipProviderCalls = 0
            val baresip = BaresipSipEngine(
                port = port,
                listener = listener,
                socksTurnRelayProvider = { baresipProviderCalls++; c.pluginPort },
            )
            baresip.syncAccounts(listOf(c.account))

            val linphoneAdmitted = linphoneAdmission is SocksTurnRelayPolicy.Admission.SocksTurnPlugin
            val baresipAdmitted = port.added.size == 1 && listener.registrations.none { it.state == RegistrationState.ERROR }

            assertEquals("${c.name}: admission parity", c.expectAdmitted, linphoneAdmitted)
            assertEquals("${c.name}: baresip parity", linphoneAdmitted, baresipAdmitted)
            assertEquals("${c.name}: linphone provider calls", if (c.expectProviderCalled) 1 else 0, linphoneProviderCalls)
            assertEquals("${c.name}: baresip provider calls", linphoneProviderCalls, baresipProviderCalls)
            assertTrue(
                "${c.name}: zero secret leaks in logs",
                listener.logs.none {
                    it.contains("SOCKS_PASS_SENTINEL") || it.contains("TURN_PASS_SENTINEL")
                },
            )
        }
    }

    @Test
    fun linphoneEngineWiringDisablesStunIceNeverUsesCoreGlobalForcedRelayAndImplementsRelayLifecycle() {
        val linphone = readRepoFile("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")

        // Uses shared engine-neutral admission with nativeTurnRelayCapable = false.
        assertTrue(linphone.contains("socksTurnRelayProvider: (SipAccount) -> Int?"))
        assertTrue(linphone.contains("SocksTurnRelayPolicy.admit("))
        assertTrue(linphone.contains("nativeTurnRelayCapable = false"))

        // Never touches Core-global setForcedIceRelayEnabled.
        assertFalse(linphone.contains("setForcedIceRelayEnabled"))

        // Plugin-relayed SOCKS+TURN branch explicitly disables STUN and ICE with stunServer = null.
        val pluginNatIdx = linphone.indexOf("SocksTurnRelayPolicy.MediaNatMode.PLUGIN_RELAY_NO_STUN_ICE ->")
        val directNatIdx = linphone.indexOf("SocksTurnRelayPolicy.MediaNatMode.DIRECT_WITH_STUN ->", pluginNatIdx)
        assertTrue("missing PLUGIN_RELAY_NO_STUN_ICE branch", pluginNatIdx >= 0 && directNatIdx > pluginNatIdx)
        val pluginNatWindow = linphone.substring(pluginNatIdx, directNatIdx)
        assertTrue(pluginNatWindow.contains("natPolicy.stunServer = null"))
        assertTrue(pluginNatWindow.contains("natPolicy.setStunEnabled(false)"))
        assertTrue(pluginNatWindow.contains("natPolicy.setIceEnabled(false)"))
        assertFalse(pluginNatWindow.contains("natPolicy.stunServer = \""))
        assertFalse(pluginNatWindow.contains("setStunEnabled(true)"))
        assertFalse(pluginNatWindow.contains("setIceEnabled(true)"))

        // Plugin-relayed calls are NOT placed in relayRequiredByKey (ICE is disabled).
        assertTrue(linphone.contains("accountId !in socksTurnBindings"))

        // Re-INVITE on network change and fail-closed termination on TURN refresh loss.
        val reinviteIdx = linphone.indexOf("override fun reinviteActiveRelayCalls(relayKey: String)")
        assertTrue("missing reinviteActiveRelayCalls", reinviteIdx >= 0)
        val reinviteWindow = linphone.substring(reinviteIdx, minOf(linphone.length, reinviteIdx + 1600))
        assertTrue(reinviteWindow.contains("call.update(params)"))

        val terminateIdx = linphone.indexOf("override fun terminateRelayCallsOnFailure(relayKey: String, reason: String)")
        assertTrue("missing terminateRelayCallsOnFailure", terminateIdx >= 0)
        val terminateWindow = linphone.substring(terminateIdx, minOf(linphone.length, terminateIdx + 800))
        assertTrue(terminateWindow.contains("finishCall(key, \"TURN media relay lost\")"))
        assertTrue(terminateWindow.contains("hangup(key)"))
        // Never logs raw relayKey or reason.
        assertFalse(terminateWindow.contains("\$relayKey"))
        assertFalse(terminateWindow.contains("\$reason"))
    }

    @Test
    fun appWiresSharedSocksTurnProviderAndEventCallbacksIdenticallyToBothEngines() {
        val app = readRepoFile("src/main/java/org/evensteven/phone/EvenStevenApp.kt")
        val coordinator = readRepoFile("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val manager = readRepoFile("src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt")

        // Exact same shared provider reference injected into BOTH engines
        // (#25 provider seam): the app injects it once into the shared
        // factory context; both providers pass it to their adapters.
        val occurrences = Regex("socksTurnRelayProvider\\s*=\\s*::socksTurnPluginRelayPort").findAll(app).count()
        assertEquals("shared context must inject ::socksTurnPluginRelayPort exactly once", 1, occurrences)
        val linphoneProvider = readRepoFile(
            "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt"
        )
        val baresipProvider = readRepoFile(
            "src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngineFactoryProvider.kt"
        )
        assertTrue(linphoneProvider.contains("socksTurnRelayProvider = context.socksTurnRelayProvider"))
        assertTrue(baresipProvider.contains("socksTurnRelayProvider = context.socksTurnRelayProvider"))

        // Relay lifecycle callbacks wired through coordinator to active SipEngine.
        assertTrue(app.contains("onSocksTurnRebound ="))
        assertTrue(app.contains("callCoordinator.onSocksTurnRelayRebound(relayKey)"))
        assertTrue(app.contains("onSocksTurnMediaFailed ="))
        assertTrue(app.contains("callCoordinator.onSocksTurnRelayMediaFailed(relayKey, reason)"))

        assertTrue(coordinator.contains("eng.reinviteActiveRelayCalls(relayKey)"))
        assertTrue(coordinator.contains("engine?.terminateRelayCallsOnFailure(relayKey, reason)"))
        // Issue #625 TURN leg: fixed date reason codes are allowlisted
        // into the coordinator log line (raw reasons never logged), as is
        // turn-auth-failed so credential/nonce rejections stay diagnosable.
        assertTrue(coordinator.contains("tls-cert-date-expired"))
        assertTrue(coordinator.contains("tls-cert-date-not-yet-valid"))
        assertTrue(coordinator.contains("sip-leg-lost"))
        assertTrue(coordinator.contains("turn-auth-failed"))
        assertTrue(coordinator.contains("reason=\$reason"))

        // EmbeddedTailscaleManager rebinds SOCKS+TURN before the embeddedTailscaleEnabled early return.
        val onAvailIdx = manager.indexOf("override fun onAvailable(network: Network)")
        val socksRebindIdx = manager.indexOf("socksTurnController.onNetworkAvailable(network)", onAvailIdx)
        val enabledCheckIdx = manager.indexOf("if (!enabled) return@launch", onAvailIdx)
        assertTrue(onAvailIdx >= 0 && socksRebindIdx > onAvailIdx && enabledCheckIdx > socksRebindIdx)
    }
}
