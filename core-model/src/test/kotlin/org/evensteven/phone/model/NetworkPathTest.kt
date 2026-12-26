package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPathTest {
    private val direct = SipAccount(displayName = "a", username = "a", password = "", domain = "sip.example.test")
    private val tailscale = direct.copy(useEmbeddedTailscale = true)
    private val oldSocks = direct.copy(
        signalingProxyType = SignalingProxyType.SOCKS5, signalingProxyHost = "socks.example.test",
    )
    private val relayed = oldSocks.copy(
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY, turnRelayHost = "turn.example.test",
    )

    @Test fun `stored lines show the path they already use`() {
        assertEquals(NetworkPath.DIRECT, direct.networkPath)
        assertEquals(NetworkPath.TAILSCALE, tailscale.networkPath)
        assertEquals(NetworkPath.SOCKS_TURN, relayed.networkPath)
        assertEquals(NetworkPath.SOCKS_TURN, oldSocks.copy(useEmbeddedTailscale = true).networkPath)
        // The engines never acted on "preferred", so such a line really is direct.
        assertEquals(NetworkPath.DIRECT, direct.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED).networkPath)
    }

    @Test fun `saving a line on its own path changes nothing`() {
        listOf(direct, tailscale, relayed, oldSocks).forEach {
            assertEquals(it, it.onNetworkPath(it.networkPath, keepDirectAudio = true))
        }
    }

    @Test fun `only an old SOCKS line may keep direct audio`() {
        assertTrue(oldSocks.audioBypassesPath)
        assertFalse(oldSocks.onNetworkPath(NetworkPath.SOCKS_TURN).audioBypassesPath)
        assertFalse(direct.onNetworkPath(NetworkPath.SOCKS_TURN, keepDirectAudio = true).audioBypassesPath)
    }

    @Test fun `non-canonical stored combos normalize to the shown path on save`() {
        // RELAY_PREFERRED is advisory only (the engines treat it as direct), so
        // saving the shown DIRECT path stores OFF.
        assertEquals(
            MediaRelayPolicy.OFF,
            direct.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED)
                .onNetworkPath(NetworkPath.DIRECT).mediaRelayPolicy,
        )
        // SOCKS5 wins over the tailscale flag in both engines, so saving the
        // shown SOCKS+TURN path clears the masked flag.
        assertFalse(
            oldSocks.copy(useEmbeddedTailscale = true)
                .onNetworkPath(NetworkPath.SOCKS_TURN, keepDirectAudio = true).useEmbeddedTailscale,
        )
        // RELAY_ONLY without SOCKS5 shows as SOCKS+TURN; saving there stores
        // SOCKS5 (the editor blocks saving until the SOCKS5 server is entered).
        val relayOnly = direct.copy(
            mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY, turnRelayHost = "turn.example.test",
        )
        assertEquals(NetworkPath.SOCKS_TURN, relayOnly.networkPath)
        assertEquals(SignalingProxyType.SOCKS5, relayOnly.onNetworkPath(NetworkPath.SOCKS_TURN).signalingProxyType)
    }

    @Test fun `changing the path turns the earlier one off and keeps its servers`() {
        val moved = relayed.onNetworkPath(NetworkPath.TAILSCALE)
        assertEquals(NetworkPath.TAILSCALE, moved.networkPath)
        assertEquals(SignalingProxyType.NONE, moved.signalingProxyType)
        assertEquals(MediaRelayPolicy.OFF, moved.mediaRelayPolicy)
        assertEquals(relayed, moved.onNetworkPath(NetworkPath.SOCKS_TURN))
        assertEquals(direct, tailscale.onNetworkPath(NetworkPath.DIRECT))
    }
}
