package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1488 follow-up (S20 finding): the ~30 s own-network-loss wait never started
 * while a separate VPN app (Tailscale) kept its VPN network up with INTERNET —
 * ownNetworkGone() counted the VPN as the phone's own network. The selection
 * must count only networks that also have NET_CAPABILITY_NOT_VPN: a VPN with
 * INTERNET must not count as own network present (loss must arm the grace) and
 * must not count as network back either (recovery must not cancel it).
 *
 * JVM source pin (precedent: SipForegroundServiceDnsThreadingTest): the service
 * callback cannot be unit-driven without an Android service harness, so the
 * VPN-excluded selection is pinned on source shape inside ownNetworkGone().
 */
class OwnNetworkGoneVpnExcludedPinTest {

    private fun mainSource(): String = listOf(
        File("src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
        File("app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String {
        val from = mainSource().indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = mainSource().indexOf(end, from)
        assertTrue("missing section end: $end after $start", to > from)
        return mainSource().substring(from, to)
    }

    @Test
    fun ownNetworkGone_selectionRequiresNotVpnAlongsideInternet() {
        val sel = section("private fun ownNetworkGone", "private fun registerNetworkRecoveryCallback")
        val internetAt = sel.indexOf("NET_CAPABILITY_INTERNET")
        assertTrue("own-network selection must still require INTERNET", internetAt >= 0)
        val notVpnAt = sel.indexOf("NET_CAPABILITY_NOT_VPN")
        assertTrue(
            "VPN-excluded shape: own-network selection must require NET_CAPABILITY_NOT_VPN " +
                "so a separate VPN app's network (INTERNET, NOT_VPN cleared) never counts",
            notVpnAt >= 0,
        )
        assertTrue(
            "both capability checks must sit in the same ownNetworkGone selection",
            notVpnAt > internetAt,
        )
        assertTrue(
            "selection must AND the two requirements on the network's capabilities",
            sel.contains("&&") || sel.contains("== true"),
        )
    }

    @Test
    fun lossStillArmsAndBackStillCancelsThroughOwnNetworkGone() {
        val onLost = section("override fun onLost(", "override fun onLinkPropertiesChanged")
        assertTrue(
            "loss must arm the grace only through ownNetworkGone()",
            onLost.contains("if (ownNetworkGone())"),
        )
        val onAvailable = section("override fun onAvailable(", "override fun onLost(")
        assertTrue(
            "network back must cancel only through !ownNetworkGone()",
            onAvailable.contains("if (!ownNetworkGone())"),
        )
    }
}
