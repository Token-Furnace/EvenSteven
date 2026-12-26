package org.evensteven.phone.network

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * E3 source-shape pin (the NetworkCallback lambda and the state-transition
 * block have no unit harness seam from this module's tests): a switch verdict
 * missed while tsnet is not RUNNING must be remembered (pendingNetworkRecovered)
 * and posted once on the next RUNNING transition; startup (lastRunning false)
 * must not arm it.
 */
class EmbeddedTailscalePendingRecoveredPinTest {

    private fun source(): String = listOf(
        File("src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"),
        File("app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"),
    ).first { it.exists() }.readText()

    @Test fun missedVerdictRememberedAndPostedOnceOnRunningTransition() {
        val src = source()
        // RUNNING transition: deferred post once, flag cleared.
        val runningBlock = src.substringAfter("EmbeddedTailscaleState.RUNNING -> {")
            .substringBefore("EmbeddedTailscaleState.STARTING -> {")
        assertTrue("RUNNING transition must clear the pending flag", runningBlock.contains("pendingNetworkRecovered = false"))
        assertTrue("RUNNING transition must post the deferred onNetworkRecovered once", runningBlock.contains("mainHandler.post { onNetworkRecovered() }"))
        // onAvailable fire-time miss remembers only when established (lastRunning).
        val fireBlock = src.substringAfter("delay(1500L)")
            .substringBefore("override fun onLinkPropertiesChanged")
        assertTrue("fire-time miss must remember pending", fireBlock.contains("pendingNetworkRecovered = true"))
        assertTrue("fire-time remember gated on lastRunning", fireBlock.contains("} else if (lastRunning) {"))
        // onAvailable while not RUNNING remembers only mid-switch (lastRunning).
        val availBlock = src.substringAfter("override fun onAvailable(network: Network) {")
            .substringBefore("override fun onLinkPropertiesChanged")
        assertTrue("onAvailable miss branch remembers pending gated on lastRunning", availBlock.contains("} else if (lastRunning) {"))
        assertTrue("onAvailable miss branch sets pending", availBlock.contains("pendingNetworkRecovered = true"))
    }
}
