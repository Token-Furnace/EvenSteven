package org.evensteven.phone.network

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1209 wiring pins (host source-presence precedent, see
 * EmbeddedTailscaleReuseProbeTest): the async relay-setup date failure must
 * reach the app layer through the bridge listener and the epoch guard, and
 * the ensure path must stay delegation-only (no cached-port short circuit).
 */
class EmbeddedTailscaleDateFailureWiringTest {

    private val manager: String = listOf(
        File("src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"),
        File("app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"),
    ).first { it.exists() }.readText()

    private val bridge: String = listOf(
        File("src/withTailscale/java/org/evensteven/phone/network/BundledTailnetBridge.kt"),
        File("app/src/withTailscale/java/org/evensteven/phone/network/BundledTailnetBridge.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun ensureSipRelayInstallsAsyncDateListenerOnce() {
        assertTrue(
            "ensureSipRelay must install the async date failure listener",
            manager.contains("installRelayDateFailureListenerOnce()"),
        )
        assertTrue(
            "listener install must be once-only (CAS)",
            manager.contains("dateFailureListenerInstalled.compareAndSet(false, true)"),
        )
    }

    @Test
    fun staleCompletionGuardWired() {
        assertTrue(
            "date failure handler must discard stale completions via the epoch guard",
            manager.contains("relayDateFailureStale(relayEnsureEpoch, relayTestEpoch, key)"),
        )
    }

    @Test
    fun bundledBridgeForwardsGoDateCallback() {
        assertTrue(
            "bundled bridge must forward the gomobile RelayDateFailureCallback",
            bridge.contains("setRelayDateFailureCallback"),
        )
    }

    @Test
    fun relayReadyEventDoesNotAutoRegister() {
        assertTrue(
            "ready listener must be installed once",
            manager.contains("installRelayReadyListenerOnce()"),
        )
        assertFalse(
            "ready handler must not auto re-register (double-REGISTER guard)",
            manager.contains("onRelayReady(key)") && manager.contains("refreshRegistrations"),
        )
    }
}
