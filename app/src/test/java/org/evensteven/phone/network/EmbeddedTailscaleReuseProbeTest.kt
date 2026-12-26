package org.evensteven.phone.network

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #598 residual 2: the relay-reuse cert-date probe. Every
 * [EmbeddedTailscaleManager.ensureSipRelay] gate apply must delegate to the
 * Go bridge fast path (which re-probes a reused relay's remote TLS leg so a
 * certificate rotated expired on a live relay surfaces fail-closed) instead
 * of short-circuiting on the cached port map.
 *
 * Host source-presence pin in the CertDateRenderSeamTest file-reading
 * precedent (no Robolectric/Compose UI test infra in this repo): the wiring
 * needs the Android runtime to execute, so the host test pins it in source.
 */
class EmbeddedTailscaleReuseProbeTest {

    private val etm: String = listOf(
        File("src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"),
        File("app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun reusedSipRelayDelegatesToBridgeInsteadOfCachedPort() {
        assertFalse(
            "cache-hit early return must be gone so every gate apply re-probes through the bridge",
            etm.contains("relayPorts[key]?.let"),
        )
        assertTrue(
            "every gate apply must delegate to the native bridge ensureSipRelay",
            etm.contains("nativeBridge.ensureSipRelay"),
        )
    }
}
