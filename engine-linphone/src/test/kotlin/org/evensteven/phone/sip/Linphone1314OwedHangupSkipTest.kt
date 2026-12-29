package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1330 marker consumption (sip-net settle ask on #1330, agreed by silence):
 * checkRepair skips calls that owe a hang-up - they must hang up first, never
 * repaired or resumed (#1330 spec item 5). The marker exists ONCE on the
 * SipEngine contract (query default-off, push seam default no-op); LinphoneEngine
 * stores it once behind the two overrides; checkRepair excludes owesHangup(key)
 * keys from the repair pass (eligible filter). RED on clean main where the seam
 * does not exist.
 */
class Linphone1314OwedHangupSkipTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
    private val contract = File("../sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngine.kt").readText()

    @Test
    fun markerQueryExistsOnceOnContractDefaultOff() {
        val decl = "fun owesHangup(key: String): Boolean = false"
        assertTrue("marker query missing on SipEngine contract", contract.contains(decl))
        assertEquals("marker query must exist ONCE", 1, contract.split(decl).size - 1)
    }

    @Test
    fun pushSeamExistsOnceOnContractDefaultNoOp() {
        val decl = "fun noteOwedHangup(key: String, owed: Boolean) {}"
        assertTrue("push seam missing on SipEngine contract", contract.contains(decl))
        assertEquals("push seam must exist ONCE", 1, contract.split(decl).size - 1)
    }

    @Test
    fun linphoneEngineStoresTheMarkerOnce() {
        assertTrue("storage field missing", engine.contains("private val owedHangupKeys"))
        assertTrue(
            "query override missing",
            engine.contains("override fun owesHangup(key: String): Boolean = key in owedHangupKeys"),
        )
        val pushAt = engine.indexOf("override fun noteOwedHangup(key: String, owed: Boolean) {")
        assertTrue("push override missing", pushAt >= 0)
        val window = engine.substring(pushAt, pushAt + 300)
        assertTrue("debt recorded", window.contains("owedHangupKeys.add(key)"))
        assertTrue("debt discharged", window.contains("owedHangupKeys.remove(key)"))
    }

    @Test
    fun productionRepairEligibilitySendsNormalCallAndSkipsOwedHangup() {
        val ended = emptySet<String>()
        val sent = emptySet<String>()
        val fakeDebt = mutableSetOf("owed")
        val normalAttempted = mutableListOf<String>()
        val normalEligible = linphoneRepairCallEligible("normal", ended, sent) {
            normalAttempted += it
            it in fakeDebt
        }
        assertTrue("healthy control reaches repair sender", normalEligible)
        assertEquals(listOf("normal"), normalAttempted)

        val owedAttempted = mutableListOf<String>()
        val owedEligible = linphoneRepairCallEligible("owed", ended, sent) {
            owedAttempted += it
            it in fakeDebt
        }
        assertTrue("fake debt observer saw the assigned call", owedAttempted == listOf("owed"))
        assertTrue("call owing BYE is skipped", !owedEligible)
    }
}
