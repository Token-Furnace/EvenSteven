package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #851 Telemetry 2 source pins: `UnifiedCallCoordinator` needs an Android
 * runtime, so the hook wiring is pinned in source like
 * [SipLineLabelSnapshotWiringTest] (precedent: the coordinator is not host-
 * instantiable). The trace write happens exactly once, on connect only; every
 * end path spends the trace for its own call key.
 */
class SipCallTraceWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
    ).first { it.exists() }.readText()

    private val repository: String = listOf(
        File("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"),
    ).first { it.exists() }.readText()

    private fun section(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = text.indexOf(end, from)
        assertTrue("missing section end: $end", to > from)
        return text.substring(from, to)
    }

    @Test
    fun traceIsWrittenOnlyOnConnectAfterTheConnectedTransition() {
        assertEquals(1, Regex("traceSipCallConnect\\(").findAll(coordinator).count())
        val connected = section(coordinator, "override fun onCallConnected(", "override fun onCallEnded")
        val hook = connected.substringAfter("SipCallTransitions.connected(")
            .substringBefore("CustomRingbackManager.stop()")
        assertTrue(hook.contains("?: return"))
        assertTrue(hook.contains("callLogRepository.traceSipCallConnect("))
        assertTrue(hook.contains("connectedAtMs = updated.connectedAtMs"))
    }

    @Test
    fun declinedOrFailedBeforeConnectNeverTraces() {
        // the single trace write lives in onCallConnected, so no decline,
        // answer or hold path can trace a call that never connected
        val rejected = section(coordinator, "override fun onIncomingRejected(", "override fun onCallRinging(")
        assertFalse("a declined call must not trace", rejected.contains("traceSipCallConnect("))
        val answered = section(coordinator, "fun answerSipCall(", "fun setSipHold(")
        assertFalse("answering must not trace by itself", answered.contains("traceSipCallConnect("))
    }

    @Test
    fun everyEndPathSpendsTheTraceForItsOwnCallKey() {
        val ended = section(coordinator, "override fun onCallEnded(", "override fun onSipVideoUpgradeRejected(")
        assertEquals(4, Regex("clearSipCallTrace\\(").findAll(ended).count())
        // every clear passes the ending call's own key, never another leg's
        Regex("clearSipCallTrace\\([^)]*\\)").findAll(ended).forEach {
            assertEquals("clearSipCallTrace(callKey)", it.value)
        }
    }

    @Test
    fun conferenceLegEarlyReturnSpendsTheTraceBeforeItReturns() {
        val leg = coordinator.substringAfter("conference-leg end path publishes before the early return.")
        val spendAt = leg.indexOf("callLogRepository.clearSipCallTrace(callKey)")
        val returnAt = leg.indexOf("\n                return")
        assertTrue("conference-leg end must spend the trace", spendAt >= 0)
        assertTrue("trace spent before the early return", spendAt < returnAt)
    }

    @Test
    fun secondaryBranchSpendsTheTraceBeforeItsReturn() {
        val secondary = coordinator.substringAfter("secondary-leg end path publishes after the #532 flow.")
        val spendAt = secondary.indexOf("callLogRepository.clearSipCallTrace(callKey)")
        val returnAt = secondary.indexOf("\n            return")
        assertTrue("secondary end must spend the trace", spendAt >= 0)
        assertTrue("trace spent before the return", spendAt < returnAt)
    }

    @Test
    fun unknownKeyEarlyReturnDefensivelySpendsTheTrace() {
        val unknown = coordinator.substringAfter("an untracked end still spends any trace of this call.")
        assertTrue(unknown.contains("callLogRepository.clearSipCallTrace(callKey)"))
        val spendAt = unknown.indexOf("callLogRepository.clearSipCallTrace(callKey)")
        val returnAt = unknown.indexOf("\n            return")
        assertTrue("defensive spend precedes the early return", spendAt >= 0 && spendAt < returnAt)
    }

    @Test
    fun primaryNormalEndSpendsTheTraceBeforeClearingTheCall() {
        val primary = coordinator.substringAfter("blockReason = info.silencedReason(ended.direction),")
        val clearAt = primary.indexOf("callLogRepository.clearSipCallTrace(callKey)")
        val clearCallAt = primary.indexOf("clearSipActiveCall(callKey)")
        assertTrue("normal end must spend the trace", clearAt >= 0)
        assertTrue("trace spent before the call is cleared", clearAt < clearCallAt)
    }

    @Test
    fun clearSipCallLogsWipesTraces() {
        val cleared = section(repository, "fun clearSipCallLogs() {", "fun deleteCallRecord(")
        assertTrue(cleared.contains("db.delete(\"sip_call_trace\", null, null)"))
    }

    @Test
    fun appStartReconcilesTracesOnceOffTheMainThread() {
        val app = listOf(
            File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
            File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
        ).first { it.exists() }.readText()
        assertTrue(app.contains("telemetry2-reconcile"))
        assertTrue(app.contains("runCatching { callLogRepository.reconcileTraceRows() }"))
    }
}
