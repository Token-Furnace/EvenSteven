package org.evensteven.phone.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #833 slice b item 2: source pins for the SIP busy (486) carry seam.
 *
 * Read-only pins over the production sources, mirroring
 * CallFailureSurfaceWiringTest.kt style. They pin the carry chain the seats
 * verified (G3 CHECK3 B2 + check 135-subq): on base the outgoing SIP 486 busy
 * chain reaches _lastCallFailure exactly once through
 * UCC.onCallEnded :3117 -> VoipConnection.markDisconnected read-only capture
 * publish -> reportCallFailure :513-514 (remove-once, ownership-gated).
 * Busy chain fields: label "SIP 486" (telecomDisconnectText code-only shape)
 * -> telecomLabel -> sipStatus=486 via SIP_STATUS_PATTERN.
 */
class B833BusyCarryPinsTest {

    private val repoRoot: File by lazy {
        var dir = File("").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            val parent = dir.parentFile ?: break
            dir = parent
        }
        dir
    }

    private fun repoFile(rel: String): File {
        val f = File(repoRoot, rel)
        assertTrue("missing source file: $f", f.isFile)
        return f
    }

    private fun read(rel: String): String = repoFile(rel).readText()

    @Test
    fun ucc_onCallEnded_callsMarkDisconnectedRemoveOnceWithTelecomText() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val seam = "val conn = sipConnections.remove(callKey)"
        val seamIdx = ucc.indexOf(seam)
        assertTrue("onCallEnded busy carry conn capture remove-once present", seamIdx >= 0)
        val after = ucc.substring(seamIdx).substringBefore("val secondaryInfo = _sipSecondaryLeg.value")
        assertTrue("registered-conn path calls markDisconnected", after.contains("conn.markDisconnected("))
        assertTrue("carries cause=cause", after.contains("cause = cause,"))
        assertTrue("carries label=telecomText.label", after.contains("label = telecomText.label,"))
        assertTrue("carries description=telecomText.description", after.contains("description = telecomText.description,"))
        assertTrue("carries reason=telecomText.reason", after.contains("reason = telecomText.reason"))
        assertTrue("carry branch gated pendingEnd==null && !alreadyEnded",
            after.contains("else if (pendingEnd == null && !alreadyEnded && endedInfo != null)"))
        assertTrue("carry publishes via reportCallFailure(CauseChain(",
            after.contains("reportCallFailure(") && after.contains("CauseChain("))
        // remove-once: the seam appears in onCallEnded (and requestSipEnd finish uses remove(callId))
        val region = ucc.substring(ucc.indexOf("override fun onCallEnded"))
        val removeOnce = "sipConnections.remove(callKey)"
        assertTrue("remove-once seam present in onCallEnded", region.contains(removeOnce))
    }

    @Test
    fun voip_markDisconnected_ownershipGateBeforePublishAndPatternExtracts486() {
        val vcs = read("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
        val gateIdx = vcs.indexOf("if (!sipCallId.isNullOrBlank())")
        val publishIdx = vcs.indexOf("reportCallFailure(chain, ")
        assertTrue("ownership gate precedes publish in markDisconnected", gateIdx >= 0 && publishIdx > gateIdx)
        assertTrue("publish refused guard logged",
            vcs.contains("voip_disconnect_cause publish refused"))
        assertTrue("SIP_STATUS_PATTERN code-only shape declared robust suffix, Q.850 cause captured (B1)",
            vcs.contains("SIP_STATUS_PATTERN =") &&
                vcs.contains("Regex(\"^SIP[ ]([1-6]") &&
                vcs.contains("Q\\\\.850[ ](?:cause=)?"))
        assertTrue("Q.850 cause carried into the chain from the label (B1)",
            vcs.contains("sipReasonCause = telecomLabel"))
        assertTrue("sipStatus extracted from label via pattern",
            vcs.contains("SIP_STATUS_PATTERN.matchEntire(it)?.groupValues?.getOrNull(1)?.toIntOrNull()"))
    }

    @Test
    fun coordinator_writesTheFailureSlotOnlyThroughTheFailureGate() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        assertTrue("reportCallFailure goes through the gate",
            Regex("""fun reportCallFailure\(chain: CauseChain, target: FailedCallTarget\? = null\) \{\s*(?://[^\n]*\s*)?if \(isFailureClass\(chain\)\) \{\s*failedCallTarget = target\?\.let \{ chain to it \}\s*failedCallFacts = chain to failedCallFactsFor\(target\?\.lineId\)\s*\}\s*_lastCallFailure\.update \{ pending -> pendingFailureAfter\(pending, chain\) \}\s*\}""")
                .containsMatchIn(ucc))
        // A direct write would let a normal end close an unread failure dialog.
        val writes = Regex("""_lastCallFailure\.(?:value = .*|update|getAndUpdate|updateAndGet|tryEmit|emit|compareAndSet).*""")
            .findAll(ucc).map { it.value }.toList()
        assertTrue("only the gate and consume write the slot, found $writes",
            writes.size == 2 && writes.count { it == "_lastCallFailure.value = null" } == 1)
        val cellular = ucc.substringAfter("onCellularCallFailure = { chain, target ->").substringBefore("callLogRepository.noteCallFailure(chain)")
        assertTrue("SIM ends report through the gate", cellular.contains("reportCallFailure(chain, target)"))
        val noFinal = ucc.substringAfter("private fun publishNoFinalResponseClass(").substringBefore("override fun onCallEnded(")
        assertTrue("no-answer-from-server ends report through the gate", noFinal.contains("reportCallFailure("))
    }

    @Test
    fun ucc_secondaryLegPublishesBeforeEarlyReturn() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val ocStart = ucc.indexOf("override fun onCallEnded")
        val region = ucc.substring(ocStart)
        val pub = region.indexOf("publishNoFinalResponseClass(")
        val infoIdx = region.indexOf("val info = _sipActiveCall.value")
        assertTrue("secondary-leg publish present in onCallEnded", pub >= 0)
        assertTrue("publish precedes the primary early-return read", infoIdx < 0 || pub < infoIdx)
    }

    @Test
    fun telecomDisconnectText_busy486LabelCodeOnlyShape() {
        val sct = read("app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt")
        assertTrue("final response code-only SIP <code> label shape",
            sct.contains("SIP " + '$' + "code"))
    }

    @Test
    fun lineNotOnline_isSavedAsFailedRow_onlyForThatRejection() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val rejected = ucc.substringAfter("is RouteResult.Rejected -> {").substringBefore("is RouteResult.Proceed")
        assertTrue("a not-registered line saves the attempt",
            Regex("as\\? RouteError\\.SipAccountNotOnline\\)\\?\\.let \\{\\s*recordLineNotOnline\\(").containsMatchIn(rejected))
        val record = ucc.substringAfter("private fun recordLineNotOnline(").substringBefore("private fun executeDecision(")
        assertTrue("row is FAILED", record.contains("direction = CallDirection.FAILED"))
        assertTrue("row carries the line state", record.contains("lineStateText(error)"))
        assertTrue("row carries the cause", record.contains("causeJson = failureSnapshotJson("))
    }

    /** #833 + #834: an ended call is one row write that carries both the cause and the late transcript. */
    @Test
    fun endedSipCall_rowCarriesCauseAndTranscript_onBothPaths() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val writes = Regex("addSipCallRecord\\((.*?)\\n\\s*\\)\\n", RegexOption.DOT_MATCHES_ALL)
            .findAll(ucc).map { it.groupValues[1] }
            .filter { it.contains("durationSec = ended.durationSec") }
            .filterNot { it.contains("nameSource = snap.nameSource") }
            .toList()
        assertTrue("secondary and primary leg each write a row, found ${writes.size}", writes.size == 2)
        writes.forEach {
            assertTrue("row carries the cause",
                it.contains("causeJson = failureSnapshotJson(ended.failureFields, ended.failureVerbatim)"))
            assertTrue("row carries the transcript", it.contains("transcriptFuture = transcriptFuture"))
        }
    }

    /** #1227: the deferred-end row is a third ended-row write; it must carry the cause. */
    @Test
    fun deferredEndRowCarriesCause() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val region = ucc.substringAfter("private fun writeDeferredEndHistoryRow(")
            .substringBefore("\n    }\n")
        assertTrue("deferred row carries the cause",
            region.contains("causeJson = failureSnapshotJson(ended.failureFields, ended.failureVerbatim)"))
        assertTrue("deferred row carries the snapshot label",
            region.contains("accountLabel = snap.lineLabel"))
    }

    /** #833 + #957: our own 486 to a blocked or busy incoming call must not open the failure dialog. */
    @Test
    fun endOfUntrackedCall_publishesNoFailure() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val ended = ucc.substringAfter("override fun onCallEnded(callKey: String, reason: String) {")
        // Only a tracked call reaches the failure/fallback publish at all; the
        // emergency branches inside that gate replace the generic failure
        // chain for never-connected emergency calls (one dialog only).
        val gate = ended.substringAfter("} else if (pendingEnd == null").substringBefore(") {")
        assertTrue("only a tracked call reports a failure, gate: $gate", gate.contains("endedInfo != null"))
        assertTrue(ended.contains("reportCallFailure(failureChain, failedCallTargetOf(endedInfo))"))
    }

    /** #833 + #957: a busy or failed call was still dialled, so the call back must ring. */
    @Test
    fun failedSipCall_countsAsRecentlyDialled() {
        val query = read("app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt")
            .substringAfter("private fun sipNumbersDialledSince(").substringBefore("private fun simNumbersDialledSince(")
        assertTrue(query.contains("direction IN (?, ?)"))
        assertTrue(query.contains("CallDirection.OUTGOING.name, CallDirection.FAILED.name"))
    }
}
