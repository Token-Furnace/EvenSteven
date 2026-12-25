package org.evensteven.phone.network

import org.evensteven.feature.TailnetBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit pins for [SocksTurnRelayController] behaviours that must stay green
 * across the SOCKS/TURN relay move to a module that builds without embedded
 * Tailscale. No Android runtime required.
 *
 * GAP pinned here: the existing [SocksTurnRelayControllerTest] covers the
 * absent-bridge / fail-closed contract only for [SocksTurnRelayController.
 * ensureSocksTurnSipRelay]. These pins cover the same contract for
 * [SocksTurnRelayController.ensureSocksSipRelay] (Slice A, SOCKS-only), which
 * was not exercised.
 */
class PinSocksTurnRelayControllerTest {

    private class FakeTailnetBridge : TailnetBridge {
        override fun start(
            stateDirectory: String,
            hostname: String,
            authKey: String,
            controlUrl: String,
            listener: TailnetBridge.Listener,
        ) = Unit
        override fun updateInterfaces(json: String) = Unit
        override fun ensureSipRelay(host: String, port: Long, transport: String, caCertPath: String): Long = -1L
        override fun ensureSocksSipRelay(
            proxyHost: String,
            proxyPort: Long,
            proxyUser: String,
            proxyPass: String,
            proxyTls: Boolean,
            host: String,
            port: Long,
            caCertPath: String,
        ): Long = 5099L
        override fun ensureSocksTurnSipRelay(
            proxyHost: String,
            proxyPort: Long,
            proxyUser: String,
            proxyPass: String,
            proxyTls: Boolean,
            host: String,
            port: Long,
            turnHost: String,
            turnPort: Long,
            turnUser: String,
            turnPass: String,
            turnRealm: String,
            turnTransport: String,
            caCertPath: String,
        ): Long = 5123L
        override fun rebindSocksTurnRelays() = Unit
        override fun setRelayEventListener(listener: TailnetBridge.RelayEventListener?) = Unit
        override fun turnRelayStats(): String = "{}"
        override fun rebindRelays() = Unit
        override fun stop() = Unit
        override fun logout() = Unit
        override fun ensureRemoteControlRelay(localPort: Long, tailnetPort: Long, requiredTag: String): Long = -1L
        override fun stopRemoteControlRelay() = Unit
    }

    @Test
    fun PinAbsentBridgeSocksSipRelayReturnsNullWithoutBridgeOrMonitor() {
        // No bridge (e.g. -PwithoutEmbeddedTailscale=true): SOCKS-only ensure
        // returns null, never instantiates the bridge, never touches the
        // network monitor, fail-closed, never direct.
        var providerCalls = 0
        var monitorCalls = 0
        val controller = SocksTurnRelayController(
            bridgeDelivered = false,
            bridgeProvider = { providerCalls++; error("must not instantiate bridge") },
            caCertPathProvider = { "" },
            ensureNetworkMonitor = { monitorCalls++ },
            mainPoster = { it.run() },
        )

        assertNull(
            controller.ensureSocksSipRelay(
                proxyHost = "socks.example", proxyPort = 443, proxyUser = "u", proxyPass = "p",
                proxyTls = false, remoteHost = "sip.example", remotePort = 5061,
            )
        )
        assertEquals(0, providerCalls)
        assertEquals(0, monitorCalls)
        assertNull(
            controller.ensureSocksSipRelay(
                proxyHost = "socks-tls.example", proxyPort = 443, proxyUser = "u", proxyPass = "p",
                proxyTls = true, remoteHost = "sip.example", remotePort = 5061,
            )
        )
        assertEquals(0, providerCalls)
        assertEquals(0, monitorCalls)
        assertEquals("{}", controller.turnRelayStats())
    }

    @Test
    fun PinSocksSipRelayInvalidParametersFailClosedWithoutBridgeCall() {
        var bridgeCalls = 0
        val bridge = FakeTailnetBridge()
        val controller = SocksTurnRelayController(
            bridgeDelivered = true,
            bridgeProvider = { bridgeCalls++; bridge },
            caCertPathProvider = { "" },
            ensureNetworkMonitor = { },
            mainPoster = { it.run() },
        )

        assertNull(
            controller.ensureSocksSipRelay(
                "", 443, "u", "p", false, "sip.example", 5061,
            )
        )
        assertNull(
            controller.ensureSocksSipRelay(
                "socks.example", 443, "u", "p", false, "", 5061,
            )
        )
        assertNull(
            controller.ensureSocksSipRelay(
                "socks.example", 0, "u", "p", false, "sip.example", 5061,
            )
        )
        assertNull(
            controller.ensureSocksSipRelay(
                "socks.example", 443, "u", "p", false, "sip.example", 0,
            )
        )
        assertEquals(0, bridgeCalls)
    }
}
