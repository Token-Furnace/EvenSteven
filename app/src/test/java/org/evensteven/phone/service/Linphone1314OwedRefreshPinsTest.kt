package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1314 settle (A) pins: a registration refresh deferred while an in-dialog
 * call update was unanswered is OWED once - run ONCE when the last call update
 * settles, when a call ends, or at the SIP-Timer-F cap (32 s), whichever first;
 * several deferred ones coalesce into one run. RED on the PR head before the
 * settle where the defer branches returned early and nothing ran them later.
 */
class Linphone1314OwedRefreshPinsTest {

    private val coordinator: String
        get() = listOf(
            File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
            File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        ).first { it.exists() }.readText()

    @Test
    fun refreshSipRegistrationsDeferArmsOwedRefresh() {
        val idx = coordinator.indexOf("fun refreshSipRegistrations()")
        assertTrue("missing refreshSipRegistrations", idx >= 0)
        val window = coordinator.substring(idx, idx + 2400)
        assertTrue(window.contains("armOwedRefresh(networkReturn = false)"))
        assertTrue(window.contains("refreshRegistrations()"))
    }

    @Test
    fun networkReturnDeferArmsOwedRefresh() {
        val idx = coordinator.indexOf("fun onNetworkAvailable()")
        assertTrue("missing onNetworkAvailable", idx >= 0)
        val window = coordinator.substring(idx, idx + 1500)
        assertTrue(window.contains("armOwedRefresh(networkReturn = true)"))
        assertTrue(window.contains("eng.onNetworkAvailable()"))
    }

    @Test
    fun deferredOnesCoalesceIntoOneCapAndOneFire() {
        // one cap runnable, armed once however many refreshes deferred
        assertTrue(coordinator.contains("owedRefreshCapArmed"))
        val armIdx = coordinator.indexOf("private fun armOwedRefresh(")
        assertTrue("missing armOwedRefresh", armIdx >= 0)
        val armWindow = coordinator.substring(armIdx, armIdx + 700)
        assertTrue(armWindow.contains("postDelayed(owedRefreshCap"))
        assertTrue(armWindow.contains("if (!owedRefreshCapArmed)"))
        // one fire consumes every owed flag together
        val fireIdx = coordinator.indexOf("private fun fireOwedRefresh(")
        assertTrue("missing fireOwedRefresh", fireIdx >= 0)
        val fireWindow = coordinator.substring(fireIdx, fireIdx + 1600)
        assertTrue(fireWindow.contains("appRefreshOwed = false"))
        assertTrue(fireWindow.contains("networkReturnOwed = false"))
        assertTrue(fireWindow.contains("OWED_REFRESH_CAP_MS"))
    }

    @Test
    fun settleTriggerFiresOwedRefresh() {
        val idx = coordinator.indexOf("override fun onCallTransactionsIdle()")
        assertTrue("missing onCallTransactionsIdle trigger", idx >= 0)
        val window = coordinator.substring(idx, idx + 400)
        assertTrue(window.contains("fireOwedRefresh()"))
    }

    @Test
    fun callEndedTriggerFiresOwedRefresh() {
        val idx = coordinator.indexOf("override fun onCallEnded(")
        assertTrue("missing onCallEnded", idx >= 0)
        val window = coordinator.substring(idx, idx + 400)
        assertTrue(window.contains("fireOwedRefresh()"))
    }

    @Test
    fun capIsSipTimerF32Seconds() {
        assertTrue(coordinator.contains("OWED_REFRESH_CAP_MS = 32_000L"))
    }

    @Test
    fun owedFireRunsNetworkThenUnconditionalAppRefresh() {
        val fireIdx = coordinator.indexOf("private fun fireOwedRefresh(")
        assertTrue("missing fireOwedRefresh", fireIdx >= 0)
        val fireWindow = coordinator.substring(fireIdx, fireIdx + 2400)
        assertTrue(fireWindow.contains("if (netOwed) onNetworkAvailable()"))
        assertTrue(fireWindow.contains("refreshSipRegistrations()"))
    }
}