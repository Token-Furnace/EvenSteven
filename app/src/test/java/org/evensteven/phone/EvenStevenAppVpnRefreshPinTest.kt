package org.evensteven.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1241 external-VPN refresh pin. The TailscaleMonitor lambda cannot be unit-
 * driven without an Android app harness, so the base refresh behavior for VPN
 * connect/disconnect is pinned on source shape: any enabled account refreshes,
 * with no kept-leg F gate (no kick precedes this event, so the verdict would be
 * vacuous true), and the "refreshing" log only when refresh actually happens.
 */
class EvenStevenAppVpnRefreshPinTest {

    private fun appSource(): String = listOf(
        File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
        File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun vpnConnectDisconnect_refreshesAnyEnabledAccountWithoutFGate() {
        val section = appSource()
            .substringAfter("tailscaleMonitor = TailscaleMonitor(this) { connected ->")
            .substringBefore("// Issue #13: construct the feature manager")
        assertTrue("VPN listener must gate on enabled accounts", section.contains("accs.any { it.enabled }"))
        assertTrue(
            "VPN listener must refresh registrations through the switch-dedupe helper",
            section.contains("switchTriggeredRefresh()"),
        )
        assertFalse(
            "VPN listener must not gate refresh on keptLegsHealthy() (vacuous true with no kick in flight)",
            section.contains("keptLegsHealthy()"),
        )
        assertTrue(
            "refreshing log must sit inside the refreshed branch after the helper",
            section.indexOf("switchTriggeredRefresh()") < section.indexOf("refreshing SIP registrations"),
        )
        assertTrue(
            "plain state log must exist for the no-accounts branch",
            section.contains("Tailscale VPN connected\""),
        )
    }
}
