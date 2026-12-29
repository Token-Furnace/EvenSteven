package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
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

    private val load = source.run {
        val start = indexOf("private fun loadHistory(")
        val end = indexOf("private companion object", start)
        require(start >= 0 && end > start)
        substring(start, end)
    }

    @Test
    fun aChangedSubscriptionMapRequiresFreshGrouping() {
        val history = emptyList<VoipConversation>() to emptyMap<String, List<VoipMessage>>()
        val snapshot = CarrierHistorySnapshot(mapOf(1 to "NZ", 2 to "GB"), history)
        assertSame(history, snapshot.forCountries(mapOf(2 to "GB", 1 to "NZ")))
        assertNull(snapshot.forCountries(mapOf(2 to "GB")))
        assertNull(snapshot.forCountries(mapOf(1 to "GB", 2 to "NZ")))
        assertNull(snapshot.forCountries(emptyMap()))
    }

    @Test
    fun roleGateRunsBeforeTheWarmCache() {
        val gateAt = load.indexOf("AndroidSmsRoleGate(context)")
        val cacheAt = load.indexOf("cache?.forCountries(countries)?.let { return it }")
        assertTrue("role gate must exist", gateAt >= 0)
        assertTrue("warm cache must exist", cacheAt >= 0)
        assertTrue(
            "role gate must be checked BEFORE the warm cache serves stale rows",
            gateAt < cacheAt,
        )
    }

    @Test
    fun roleLossClearsTheCacheForRecovery() {
        assertTrue(
            "role loss must clear the cache so the next role-granted read re-queries",
            load.contains("cache = null"),
        )
        val clearAt = load.indexOf("cache = null")
        val gateAt = load.indexOf("AndroidSmsRoleGate(context)")
        assertTrue("cache cleared inside the not-held branch after the gate", clearAt > gateAt)
    }
}
