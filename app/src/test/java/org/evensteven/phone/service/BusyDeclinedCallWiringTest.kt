package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1057: a SIP call refused because another call rings or is up must leave a
 * trace. The coordinator needs Android services, so the wiring is pinned on the source.
 */
class BusyDeclinedCallWiringTest {
    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative"),
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/$relative"),
        File("../sip-api/src/main/kotlin/org/evensteven/phone/$relative"),
    ).first { it.exists() }.readText()

    private val coordinator = mainSource("service/UnifiedCallCoordinator.kt")
    private val record = coordinator
        .substringAfter("private fun recordBusyDeclinedCall(")
        .substringBefore("override fun onIncomingRejected(")

    @Test
    fun busyDeclineAnswersTheNetworkFirstThenRecordsOnce() {
        val busy = coordinator
            .substringAfter("Incoming SIP declined: busy (another call present)")
            .substringBefore("return")
        val tombstone = busy.indexOf("endedSipCallKeys.add(callKey)")
        val decline = busy.indexOf("engine?.decline(callKey, busy = true)")
        val recorded = busy.indexOf("recordBusyDeclinedCall(")
        assertTrue("tombstone=$tombstone decline=$decline record=$recorded", tombstone in 0 until decline)
        assertTrue("decline=$decline record=$recorded", decline < recorded)
    }

    @Test
    fun refusedCallerIsRecordedBlockedSilentActionsKeepMissedTrace() {
        // Only true refusals record BLOCKED: Reject/SilentReject.
        assertTrue(record.contains("decision is ScreeningDecision.Reject"))
        assertTrue(record.contains("decision is ScreeningDecision.SilentReject"))
        assertTrue(record.contains("direction = direction"))
        assertTrue(record.contains("blockReason = blockReason"))
        // Silent Apply actions record their reason on an ordinary missed row;
        // WARN/TONE Apply (and AllowRing/Abandon/fail-open) record none.
        assertTrue(record.contains("decision.reason.takeIf { decision.action.isSilent }"))
        // Notice: SILENT_NOTIFY still notifies (duringCall), SILENT does not;
        // refusals never notify.
        assertTrue(record.contains("decision.action != CallAction.SILENT"))
        val notice = record.indexOf("showMissedCallNotification(")
        assertTrue(record.indexOf("if (notifyMissed)") in 0 until notice)
    }

    @Test
    fun aLineThatIsOffRecordsNothing() {
        assertTrue(record.indexOf("if (!usable) return") in 0 until record.indexOf("addSipCallRecord("))
    }

    @Test
    fun noticeDuringACallIsSilent() {
        assertTrue(record.contains("duringCall = true"))
        val service = mainSource("service/SipForegroundService.kt")
        assertTrue(service.contains(".setSilent(duringCall)"))
        val ordinary = coordinator.substringAfter("if (ended.isMissed) {").substringBefore("// Issue #532")
        assertFalse(ordinary.contains("duringCall"))
    }

    // #1371: every refused second SIP call (duplicate caller address / max
    // calls) must leave a missed-call trace plus a notification, whoever is
    // calling. These pins exercise the new onIncomingEarlyAborted seam and
    // fail on main before the fix lands.

    @Test
    fun voipEngineListenerDeclaresOnIncomingEarlyAborted() {
        val sip = mainSource("sip/SipEngine.kt")
        assertTrue("SipEngine declares onIncomingEarlyAborted", sip.contains("fun onIncomingEarlyAborted("))
        assertTrue("onIncomingEarlyAborted takes callId", sip.contains("callId: String,"))
        assertTrue("onIncomingEarlyAborted takes number", sip.contains("number: String,"))
        assertTrue("onIncomingEarlyAborted takes name", sip.contains("name: String,"))
        assertTrue("onIncomingEarlyAborted takes hasDisplayName", sip.contains("hasDisplayName: Boolean"))
        assertTrue("onIncomingEarlyAborted defaults to no-op", sip.contains("onIncomingEarlyAborted(") && sip.contains("= Unit"))
    }

    @Test
    fun engineBindingForwardsOnIncomingEarlyAborted() {
        val binding = mainSource("sip/EngineBinding.kt")
        assertTrue("EngineBinding overrides onIncomingEarlyAborted", binding.contains("override fun onIncomingEarlyAborted("))
        assertTrue("EngineBinding forwards to delegate", binding.contains("delegate.onIncomingEarlyAborted("))
        assertTrue("EngineBinding guards with isCurrent", binding.contains("isCurrent()"))
    }

    @Test
    fun linphoneEngineOnCallLogUpdatedDetectsRefusedDuplicate() {
        val engine = mainSource("sip/LinphoneEngine.kt")
        assertTrue("LinphoneEngine overrides onCallLogUpdated", engine.contains("override fun onCallLogUpdated("))
        assertTrue("reads log.dir.name", engine.contains("log.dir.name"))
        assertTrue("reads log.status.name", engine.contains("log.status.name"))
        assertTrue("detects SIP 486", engine.contains("486"))
        assertTrue("forwards onIncomingEarlyAborted", engine.contains("onIncomingEarlyAborted("))
        assertTrue("no throwaway probe left behind", !engine.contains("HOOK1371"))
    }

    @Test
    fun coordinatorOnIncomingEarlyAbortedRecordsMissedWithNotice() {
        val coord = mainSource("service/UnifiedCallCoordinator.kt")
        assertTrue("coordinator overrides onIncomingEarlyAborted", coord.contains("override fun onIncomingEarlyAborted("))
        assertTrue("dedupes by Call-ID set", coord.contains("earlyAbortedCallIds"))
        assertTrue("skips known declined call keys", coord.contains("endedSipCallKeys"))
        assertTrue("records via addSipCallRecord", coord.contains("addSipCallRecord("))
        assertTrue("shows missed-call notification", coord.contains("showMissedCallNotification("))
        assertTrue("silent during a call (duringCall = true)", coord.contains("duringCall = true"))
        assertTrue("reuses screening decision semantics", coord.contains("ScreeningDecision.Reject") && coord.contains("ScreeningDecision.SilentReject"))
    }
}
