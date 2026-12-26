package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1314 last-push guard (c) pins: on a SOCKS+TURN relay rebound neither the
 * re-INVITE sweep nor the registration refresh fires while a call update is
 * unanswered (early-dialog setup states included) - the whole rebound is
 * deferred behind the refresh gate and OWED once the gate opens again. Really
 * broken lines still recover (gate true). RED on clean main where the gate is
 * absent from onSocksTurnRelayRebound.
 */
class Linphone1314RelayReboundGatePinsTest {

    private val coordinator: String
        get() = listOf(
            File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
            File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        ).first { it.exists() }.readText()

    @Test
    fun relayReboundDefersBehindGateBeforeReinviteAndRefresh() {
        val idx = coordinator.indexOf("fun onSocksTurnRelayRebound(")
        assertTrue("missing onSocksTurnRelayRebound", idx >= 0)
        val window = coordinator.substring(idx, idx + 1600)
        val gateAt = window.indexOf("eng.refreshGate()")
        assertTrue("rebound must sit behind the refresh gate", gateAt >= 0)
        val reinviteAt = window.indexOf("eng.reinviteActiveRelayCalls(relayKey)", gateAt)
        assertTrue("gate precedes the re-INVITE sweep", reinviteAt > gateAt)
        val refreshAt = window.indexOf("eng.refreshRegistrations()", reinviteAt)
        assertTrue("refresh still follows behind the same gate", refreshAt > reinviteAt)
    }

    @Test
    fun relayReboundDeferArmsOwedRefresh() {
        val idx = coordinator.indexOf("fun onSocksTurnRelayRebound(")
        assertTrue("missing onSocksTurnRelayRebound", idx >= 0)
        val window = coordinator.substring(idx, idx + 1600)
        assertTrue(window.contains("armOwedRefresh(networkReturn = false)"))
        assertTrue(window.contains("deferred while call update open"))
    }
}
