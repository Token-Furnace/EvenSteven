package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineNetworkCheckTest {
    @Test
    fun validatedVpnAloneDoesNotCountAsOnline() {
        assertFalse(
            hasNonVpnInternetNetwork(listOf(OfflineNetworkCheck(vpn = true, internet = true, validated = true)))
        )
    }

    @Test
    fun nonVpnInternetNetworkCountsAsOnline() {
        assertTrue(
            hasNonVpnInternetNetwork(listOf(OfflineNetworkCheck(vpn = false, internet = true, validated = false)))
        )
    }

    @Test
    fun noNetworksDoesNotCountAsOnline() {
        assertFalse(hasNonVpnInternetNetwork(emptyList()))
    }

    @Test
    fun coordinatorChecksAllNetworksAndExcludesVpnTransport() {
        val source = listOf(
            File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
            File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        ).first { it.exists() }.readText()
        assertTrue("network check must iterate connected networks", source.contains("cm.allNetworks"))
        assertTrue("network availability must use the non-VPN Internet decision", source.contains("hasNonVpnInternetNetwork"))
    }

    @Test
    fun nonVpnInternetCountsWhenMixedWithValidatedVpn() {
        assertTrue(
            hasNonVpnInternetNetwork(
                listOf(
                    OfflineNetworkCheck(vpn = true, internet = true, validated = true),
                    OfflineNetworkCheck(vpn = false, internet = true, validated = false),
                )
            )
        )
    }

    @Test
    fun nonVpnWithoutInternetDoesNotCountOnline() {
        assertFalse(
            hasNonVpnInternetNetwork(listOf(OfflineNetworkCheck(vpn = false, internet = false, validated = false)))
        )
        assertFalse(
            hasNonVpnInternetNetwork(
                listOf(
                    OfflineNetworkCheck(vpn = true, internet = true, validated = true),
                    OfflineNetworkCheck(vpn = false, internet = false, validated = false),
                )
            )
        )
    }

    @Test
    fun unvalidatedVpnAloneDoesNotCountAsOnline() {
        assertFalse(
            hasNonVpnInternetNetwork(listOf(OfflineNetworkCheck(vpn = true, internet = true, validated = false)))
        )
    }
}
