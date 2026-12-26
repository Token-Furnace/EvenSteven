package org.evensteven.phone.network

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Test

class TunnelNetworkGateTest {

    private fun tunnelAccount(id: String = "t1") = SipAccount(
        id = id,
        displayName = "t",
        username = "u",
        password = "p",
        domain = "tunnel.example.test",
        useEmbeddedTailscale = true,
    )

    private fun tailnetDomainAccount() = SipAccount(
        id = "t2",
        displayName = "t",
        username = "u",
        password = "p",
        domain = "host.tailnet-name.ts.net",
    )

    private fun directAccount() = SipAccount(
        id = "d1",
        displayName = "d",
        username = "u",
        password = "p",
        domain = "pbx.example.test",
        useEmbeddedTailscale = false,
    )

    private fun socksAccount() = SipAccount(
        id = "s1",
        displayName = "s",
        username = "u",
        password = "p",
        domain = "pbx.example.test",
        signalingProxyType = SignalingProxyType.SOCKS5,
        signalingProxyHost = "proxy.example.test",
        signalingProxyUsername = "proxyuser",
        signalingProxyAuthRequired = true,
    )

    private fun socksTurnAccount() = SipAccount(
        id = "st1",
        displayName = "s",
        username = "u",
        password = "p",
        domain = "pbx.example.test",
        signalingProxyType = SignalingProxyType.SOCKS5,
        signalingProxyHost = "proxy.example.test",
        signalingProxyUsername = "proxyuser",
        signalingProxyAuthRequired = true,
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
    )

    @Test fun tunnelOnlyWhenAllTunnel() {
        assertEquals(true, TunnelNetworkGate.tunnelOnly(listOf(tunnelAccount(), tailnetDomainAccount())))
    }

    @Test fun notTunnelOnlyWhenDirectPresent() {
        assertEquals(false, TunnelNetworkGate.tunnelOnly(listOf(tunnelAccount(), directAccount())))
    }

    @Test fun notTunnelOnlyWhenSocksPresent() {
        assertEquals(false, TunnelNetworkGate.tunnelOnly(listOf(tunnelAccount(), socksAccount())))
    }

    @Test fun notTunnelOnlyWhenSocksTurnPresent() {
        assertEquals(false, TunnelNetworkGate.tunnelOnly(listOf(tunnelAccount(), socksTurnAccount())))
    }

    @Test fun notTunnelOnlyWhenNoEnabledAccounts() {
        assertEquals(false, TunnelNetworkGate.tunnelOnly(listOf(tunnelAccount().copy(enabled = false))))
    }

    @Test fun notTunnelOnlyWhenEmpty() {
        assertEquals(false, TunnelNetworkGate.tunnelOnly(emptyList()))
    }

    @Test fun disabledAccountIgnored() {
        val disabled = directAccount().copy(enabled = false)
        assertEquals(true, TunnelNetworkGate.tunnelOnly(listOf(tunnelAccount(), disabled)))
    }
}
