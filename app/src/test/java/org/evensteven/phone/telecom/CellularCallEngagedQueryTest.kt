package org.evensteven.phone.telecom

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1551 review blocker wiring: the waiting-SIP-resume guard consults the
 * tracked-calls query [CellularCallManager.simCallEngaged] over raw calls, not
 * the display snapshot primary only, so an engaged SIM call hidden by a ringing
 * primary (call-waiting secondary) or screened out completely (quiet/hidden)
 * still blocks the resume.
 *
 * `CellularCallManager` needs an Android runtime, so this is a source-inspection
 * regression test in the style of CellularCallLifecycleOrderingTest.kt: it reads
 * CellularCallManager.kt and pins the query seam - raw tracked calls on the main
 * thread (snapshot legs only off the main thread, where raw `calls` may race
 * Telecom), conference children excluded, engaged phases DIALING/CONNECTING/ACTIVE
 * only, ON_HOLD and ringing never gating - exactly where the coordinator wiring
 * test cannot see it.
 */
class CellularCallEngagedQueryTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    @Test
    fun simCallEngaged_readsRawTrackedCallsNotTheSnapshot() {
        assertTrue("query seam must exist", source.contains("fun simCallEngaged()"))
        val query = section("fun simCallEngaged()", "\n    }")
        assertTrue(
            "main-thread path must iterate the raw tracked calls",
            query.contains("calls.any { isEngaged(it) }")
        )
        assertTrue("off-main path must fall back to the snapshot legs", query.contains("_snapshot.value"))
        assertTrue("thread check must guard the raw read", query.contains("Looper.getMainLooper()"))
        val isEngagedBody = section("private fun isEngaged(call: Call): Boolean {", "\n    }")
        assertTrue("conference children must never gate alone", isEngagedBody.contains("call.parent != null"))
        assertTrue("phase must come from the Telecom boundary mapping", isEngagedBody.contains("mapPhase(state)"))
        assertTrue("ended legs must never gate", isEngagedBody.contains("Call.STATE_DISCONNECTED"))
        assertFalse("hidden legs must stay visible to the query", isEngagedBody.contains("isHidden"))
        assertFalse("quiet legs must stay visible to the query", isEngagedBody.contains("isQuiet"))
        assertFalse("screened filters must not drop legs from the query", isEngagedBody.contains("screened"))
        val gate = section("private fun phaseEngaged(phase: CallPhase?", "\n    }")
        assertTrue("engaged phases must gate", gate.contains("CallPhase.DIALING"))
        assertTrue("engaged phases must gate", gate.contains("CallPhase.CONNECTING"))
        assertTrue("engaged phases must gate", gate.contains("CallPhase.ACTIVE"))
        assertFalse("ON_HOLD must never gate the swap confirmation", gate.contains("CallPhase.ON_HOLD"))
        assertFalse("ringing must stay open (#827)", gate.contains("CallPhase.INCOMING"))
        assertFalse("ended legs must never gate", gate.contains("CallPhase.ENDED"))
        assertFalse("disconnecting legs must never gate", gate.contains("CallPhase.DISCONNECTING"))
    }
}
