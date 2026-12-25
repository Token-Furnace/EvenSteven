package org.evensteven.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1241 D3 off-main pin. The onNetworkRecovered lambda cannot be unit-driven
 * without an Android app harness (the kept-leg verdict blocks in Go up to
 * ~2.6s), so the off-main marshaling is pinned on source shape: the
 * keptLegsHealthy() call must run inside networkCheckExecutor.execute (off the
 * main looper), and the healthy/unhealthy decision (logs + refresh) must be
 * posted back to the main looper inside that task — onNetworkRecovered itself
 * returns promptly either way.
 */
class EvenStevenAppNetworkRecoveredOffMainPinTest {

    private fun appSource(): String = listOf(
        File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
        File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun onNetworkRecovered_runsKeptLegCheckOffMainAndPostsDecisionBack() {
        val section = appSource()
            .substringAfter("onNetworkRecovered = {")
            .substringBefore("onSocksTurnRebound = { relayKey ->")
        val execAt = section.indexOf("networkCheckExecutor.execute {")
        val checkAt = section.indexOf("keptLegsHealthy()")
        val postAt = section.indexOf("Handler(Looper.getMainLooper()).post {")
        assertTrue("kept-leg check must run on the background executor", execAt >= 0 && checkAt > execAt)
        assertTrue("decision must be posted back to main inside the task", postAt > checkAt)
        assertTrue(
            "unhealthy decision must log the failure inside the posted runnable",
            section.indexOf("kept leg failed, refreshing SIP registrations") > postAt,
        )
        val failedLogAt = section.indexOf("kept leg failed, refreshing SIP registrations")
        assertTrue(
            "refresh must go through the switch-dedupe helper inside the posted runnable",
            section.indexOf("switchTriggeredRefresh()") > postAt &&
                section.indexOf("switchTriggeredRefresh()") < failedLogAt,
        )
        assertTrue(
            "healthy branch must log untouched inside the posted runnable",
            section.indexOf("tunnel lines untouched") > postAt &&
                section.indexOf("tunnel lines untouched") < failedLogAt,
        )
        assertFalse(
            "keptLegsHealthy() must not be called inline on the main looper",
            section.indexOf("keptLegsHealthy()") < execAt,
        )
    }
}
