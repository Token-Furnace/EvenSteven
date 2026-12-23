package org.evensteven.phone.scamcheck

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 SIM-path wiring pins (acceptance defect 1): the SIM ringing path
 * starts the lookup ONCE with the resolved SIM line identity; exactly-once
 * guard; delivery wiring to the warning surface seam.
 */
class ScamCallCheckSimPathWiringTest {

    private fun src(rel: String): String = listOf(
        File("src/main/java/$rel"),
        File("app/src/main/java/$rel")
    ).first { it.exists() }.readText()

    @Test
    fun simPathLineIdentityAndExactlyOncePins() {
        val cellular = src("org/evensteven/phone/telecom/CellularCallManager.kt")
        assertTrue(cellular.contains("phase == CallPhase.INCOMING"))
        assertTrue(cellular.contains("lineKey = sccLineKey"))
        assertTrue(cellular.contains("RingAccountKeys.sim("))
        assertTrue(cellular.contains("org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.start("))
        val lookups = src("org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt")
        assertTrue(lookups.contains("startedCalls[callId] = CallGate(started = true, identity = lineKey)"))
        assertTrue(lookups.contains("synchronized(lock) { startedCalls.remove(callId) }"))
        val app = src("org/evensteven/phone/EvenStevenApp.kt")
        assertTrue(app.contains("ScamCallCheckLookups.listener"))
        assertTrue(app.contains("riskSuspicious"))
    }
}
