package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Planner finding (emulator 43c09e359): right after EvenSteven loses the
 * SMS-app role, old SIM rows stay listed under the notice until restart.
 * Root cause: loadHistory returned the stale warm cache before the role gate.
 * Fix: gate first (cache cleared on loss so recovery re-reads); the list
 * drops SIM rows when the notice appears, texts untouched, rows return when
 * the role is given again. FAILING TEST FIRST: this pin fails on the old
 * order (cache before gate) and passes after the reorder.
 */
class RoleLossCacheGateTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
        File("app/src/main/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt"),
    ).firstOrNull { it.exists() }?.readText() ?: error("source not found")

    @Test
    fun roleGateRunsBeforeTheWarmCache() {
        val load = source.substringAfter("private fun loadHistory(")
        val gateAt = load.indexOf("AndroidSmsRoleGate(context)")
        val cacheAt = load.indexOf("cache?.let { return it }")
        assertTrue("role gate must exist", gateAt >= 0)
        assertTrue("warm cache must exist", cacheAt >= 0)
        assertTrue(
            "role gate must be checked BEFORE the warm cache serves stale rows",
            gateAt < cacheAt,
        )
    }

    @Test
    fun roleLossClearsTheCacheForRecovery() {
        val load = source.substringAfter("private fun loadHistory(")
        assertTrue(
            "role loss must clear the cache so the next role-granted read re-queries",
            load.contains("cache = null"),
        )
        val clearAt = load.indexOf("cache = null")
        val gateAt = load.indexOf("AndroidSmsRoleGate(context)")
        assertTrue("cache cleared inside the not-held branch after the gate", clearAt > gateAt)
    }
}
