package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathProfilesTest {
    private fun line(id: String, user: String = id, domain: String = "sip.example.test") =
        SipAccount(id = id, displayName = id, username = user, password = "sip-pw", domain = domain)

    private fun relayLine(id: String, proxyPassword: String = "p1") = line(id).copy(
        signalingProxyType = SignalingProxyType.SOCKS5,
        signalingProxyHost = "relay.example.test", signalingProxyPort = 443,
        signalingProxyUsername = "u", signalingProxyPassword = proxyPassword,
        signalingProxyAuthRequired = true, signalingProxyTls = true,
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        turnRelayHost = "turn.example.test", turnRelayPort = 443,
        turnRelayUsername = "tu", turnRelayPassword = "tp",
    )

    private val relay = PathProfile(
        "r1", "Hotel", proxyHost = "relay.example.test", proxyPort = 443,
        turnHost = "turn.example.test", turnPort = 443, turnPassword = "secret-turn", proxyPassword = "secret-proxy",
    )

    @Test fun `old lines go to direct, tailnet and one shared relay profile`() {
        var paths = PathProfiles()
        val out = listOf(line("a"), line("b").copy(useEmbeddedTailscale = true), relayLine("c"), relayLine("d"))
            .map { old -> paths.bind(old)!!.let { (next, bound) -> paths = next; bound } }
        assertEquals(PathProfile.DIRECT_ID, out[0].pathProfileId)
        assertEquals(PathProfile.TAILNET_ID, out[1].pathProfileId)
        assertEquals(1, paths.saved.size)
        assertEquals(out[2].pathProfileId, out[3].pathProfileId)
        assertEquals(relayLine("c"), out[2].copy(pathProfileId = ""))
    }

    @Test fun `different passwords are never merged and names stay unique`() {
        val (one, _) = PathProfiles().bind(relayLine("c"))!!
        val (two, _) = one.bind(relayLine("d", proxyPassword = "p2"))!!
        assertEquals(2, two.saved.size)
        assertEquals(2, two.saved.map { it.name }.toSet().size)
    }

    @Test fun `an old SOCKS line without TURN keeps working exactly as before`() {
        listOf(MediaRelayPolicy.OFF, MediaRelayPolicy.RELAY_PREFERRED).forEach { policy ->
            val old = relayLine("c").copy(mediaRelayPolicy = policy, turnRelayHost = "", turnRelayPort = null)
            val (paths, bound) = PathProfiles().bind(old)!!
            assertEquals(MediaRelayPolicy.OFF, bound.mediaRelayPolicy)
            assertEquals(old.copy(mediaRelayPolicy = MediaRelayPolicy.OFF), bound.copy(pathProfileId = ""))
            assertTrue(paths.saved.single().directAudio)
            val withTurn = paths.saved.single().copy(directAudio = false, turnHost = "turn.example.test")
            assertEquals(MediaRelayPolicy.RELAY_ONLY, withTurn.applyTo(bound).mediaRelayPolicy)
        }
    }

    @Test fun `SOCKS wins over built-in Tailscale, as in the engines`() {
        val (paths, bound) = PathProfiles().bind(relayLine("c").copy(useEmbeddedTailscale = true))!!
        assertEquals(paths.saved.single().id, bound.pathProfileId)
        assertEquals("relay.example.test", bound.signalingProxyHost)
    }

    @Test fun `a preferred relay without SOCKS was never used, so the line stays direct`() {
        val old = line("a").copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED)
        assertEquals(PathProfile.DIRECT_ID, PathProfiles().bind(old)!!.second.pathProfileId)
    }

    @Test fun `a relay-only line without SOCKS never becomes direct`() {
        val old = line("a").copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY, turnRelayHost = "turn.example.test")
        val (paths, bound) = PathProfiles().bind(old)!!
        assertEquals(MediaRelayPolicy.RELAY_ONLY, bound.mediaRelayPolicy)
        assertFalse(paths.saved.single().isComplete)
    }

    @Test fun `a new relay profile needs a TURN server`() {
        assertTrue(relay.isComplete)
        assertTrue(relay.copy(proxyPort = null, turnPort = null).isComplete)
        assertFalse(relay.copy(turnHost = "").isComplete)
        assertFalse(relay.copy(proxyPort = 70000).isComplete)
        assertFalse(relay.copy(proxyAuthRequired = true).isComplete)
    }

    @Test fun `a missing profile is refused, never direct`() {
        assertNull(PathProfiles().bind(line("a").copy(pathProfileId = "gone")))
    }

    @Test fun `changing the path leaves nothing of the earlier one`() {
        val paths = PathProfiles(listOf(relay))
        val onRelay = paths.bind(line("a").copy(pathProfileId = "r1"))!!.second
        assertEquals("relay.example.test", onRelay.signalingProxyHost)
        val tail = paths.bind(onRelay.copy(pathProfileId = PathProfile.TAILNET_ID))!!.second
        assertEquals(line("a").copy(pathProfileId = PathProfile.TAILNET_ID, useEmbeddedTailscale = true), tail)
        assertEquals(line("a").copy(pathProfileId = PathProfile.DIRECT_ID), paths.bind(tail.copy(pathProfileId = PathProfile.DIRECT_ID))!!.second)
    }

    @Test fun `only an unused saved profile can be deleted`() {
        val paths = PathProfiles(listOf(relay))
        assertTrue(paths.canDelete("r1"))
        assertFalse(paths.canDelete(PathProfile.DIRECT_ID))
        assertFalse(paths.bind(line("a").copy(pathProfileId = "r1"))!!.first.canDelete("r1"))
    }

    @Test fun `one address is active on one path only`() {
        val a = line("a", user = "100").copy(pathProfileId = "r1")
        val b = line("b", user = "100", domain = "SIP.example.test").copy(pathProfileId = PathProfile.DIRECT_ID)
        assertNotNull(PathProfiles.conflict(a, listOf(a, b)))
        assertNull(PathProfiles.conflict(a, listOf(a, b.copy(enabled = false))))
        assertNull(PathProfiles.conflict(a, listOf(a, b.copy(pathProfileId = "r1"))))
    }

    @Test fun `text form has no secrets`() = assertFalse("secret" in relay.toString())
}
