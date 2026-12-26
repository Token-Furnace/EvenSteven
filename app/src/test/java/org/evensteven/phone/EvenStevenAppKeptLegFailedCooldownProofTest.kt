package org.evensteven.phone

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1282 (f) kept-leg-failed refresh inside the switch cooldown: the F failure
 * branch's registration proof must not be silently dropped. When the unhealthy
 * kept-leg decision lands inside SWITCH_REFRESH_COOLDOWN_MS of an earlier
 * switch-triggered refresh, the owed refresh still runs (run it anyway), with
 * its own log line — a silently suppressed refresh leaves registration stale
 * exactly when orphan-listen cut the old leg (IDLE cached-Ok network change
 * must request registration proof; the engine's onNetworkAvailable excludes
 * cached-Ok accounts, so the F-fail branch refresh is the proof path).
 *
 * Source-section pin: the unhealthy branch cannot be unit-driven without an
 * Android app harness (precedent EvenStevenAppNetworkRecoveredOffMainPinTest).
 */
class EvenStevenAppKeptLegFailedCooldownProofTest {

    private fun appSource(): String = listOf(
        File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
        File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun keptLegFailedRefreshRunsEvenInsideSwitchCooldown() {
        val section = appSource()
            .substringAfter("onNetworkRecovered = {")
            .substringBefore("onSocksTurnRebound = { relayKey ->")
        val postAt = section.indexOf("Handler(Looper.getMainLooper()).post {")
        val unhealthyAt = section.indexOf("kept leg failed, refreshing SIP registrations")
        assertTrue("unhealthy branch present", unhealthyAt > postAt)
        // The cooldown-suppressed path still refreshes: refreshSipRegistrations()
        // must be reachable inside the unhealthy branch after the dedupe helper
        // declined (the else arm), and the outcome must be logged.
        val suppressedAt = section.indexOf("inside cooldown")
        assertTrue(
            "kept-leg-failed refresh inside cooldown must run anyway with its outcome logged",
            suppressedAt > unhealthyAt,
        )
        val refreshCallAt = section.indexOf("callCoordinator.refreshSipRegistrations()")
        assertTrue(
            "owed refresh must still be requested when the dedupe helper declines",
            refreshCallAt > unhealthyAt && refreshCallAt < suppressedAt,
        )
        assertTrue(
            "suppression must still log the cooldown notice (dedupe helper unchanged)",
            appSource().indexOf("switch refresh suppressed within cooldown") >= 0,
        )
    }
}
