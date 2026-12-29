package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1330 regression pins — offline End owes the BYE (PR #1369, head
 * 5ce86d7f881cfa8a423a9b6c15886eebb0480d46).
 *
 * Biscuit repro: after a Wi-Fi drop, hanging up ~32 s+ into the outage never
 * sent a BYE — the SIP non-INVITE client transaction gives up around Timer F
 * (64*T1, ~32 s) and the immediate engine hangup Releases the dialog on a dead
 * socket before any retry, so the far leg stays up. A 16 s drop still worked.
 * The fix must cover a 45 s drop: the user End (and the auto watchdog end)
 * during the outage is deferred locally — UI closes now, mic/capture stops,
 * NO engine terminate/hangup before re-registration — and the owed BYE is
 * re-sent exactly once after the line registers again.
 *
 * The coordinator needs an Android runtime this host module does not ship
 * (no android.jar in the read-only SDK; Gradle is unrunnable offline here), so
 * the wiring is pinned as deterministic source regressions over
 * UnifiedCallCoordinator.kt / PendingBye.kt — the same source-pin style as
 * Coordinator1227RefreshProofByeTest and SipLineLabelSnapshotWiringTest.
 *
 * Red/green evidence: on PR head 5ce86d7 every pin is green. On the parent
 * b00616b0d (pre-#1330) the #1330 symbols/guards are absent and each test fails
 * red with the named missing guard. Run standalone:
 *   kotlinc OfflineEndBye1330WiringTest.kt -cp junit4 -d classes
 *   (cd <source-root-with-settings.gradle.kts> && java -cp classes:junit:hamcrest:kotlin-stdlib \
 *        org.junit.runner.JUnitCore org.evensteven.phone.service.OfflineEndBye1330WiringTest)
 */
class OfflineEndBye1330WiringTest {

    private val repoRoot: File by lazy {
        var dir = File("").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            dir = dir.parentFile ?: error("settings.gradle.kts not found from ${File("").absolutePath}")
        }
        dir
    }

    private val coord: String by lazy {
        File(repoRoot, "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt").readText()
    }

    private val bye: String by lazy {
        File(repoRoot, "app/src/main/java/org/evensteven/phone/service/PendingBye.kt").readText()
    }

    /** Substring bounded by [start] and [end]; null when either delimiter is absent or out of order. */
    private fun sectionOrNull(src: String, start: String, end: String): String? {
        val from = src.indexOf(start)
        if (from < 0) return null
        val to = src.indexOf(end, from + start.length)
        if (to < 0) return null
        return src.substring(from, to)
    }

    private fun mustSection(src: String, start: String, end: String, redMessage: String): String {
        assertTrue(redMessage, src.contains(start))
        return sectionOrNull(src, start, end)!!
    }

    // ---- Pin 1 + 3 + 4: user End during a 45 s drop is deferred, UI/mic stop now, no terminate before registration ----

    @Test
    fun userEndDuringOfflineDefersEngineHangupAndFinishesUiImmediately() {
        // requestSipEnd must offer the offline-defer branch BEFORE the normal
        // sipEnds.request send path, and return when it owns the end.
        val gateCall = "offlineEndDeferred(callId, cause, reasonText, platformEnd)"
        val gateAt = coord.indexOf(gateCall)
        assertTrue("RED #1330: requestSipEnd must call offlineEndDeferred before the normal send (with platformEnd)", gateAt >= 0)
        val ifReturn = coord.indexOf("if (offlineDefer) return", gateAt)
        val requestAt = coord.indexOf("sipEnds.request(", gateAt)
        assertTrue("RED #1330: deferred end must early-return before sipEnds.request", ifReturn > gateAt)
        assertTrue("RED #1330: the early return must precede the normal send/finish path",
            requestAt < 0 || ifReturn < requestAt)

        val defer = mustSection(
            coord,
            "private fun offlineEndDeferred(",
            "private fun networkAvailable(",
            "RED #1330: offlineEndDeferred() defer branch is missing — offline user End would hangup a dead socket"
        )

        // The defer branch records the owed end, pauses the engine, stashes
        // attribution and finishes locally — but must NOT hangup/terminate.
        assertTrue("RED #1330: defer must record the owed BYE with the user cause",
            defer.contains("pendingByes.record(callId, accountId, SystemClock.elapsedRealtime(), cause)"))
        assertTrue("RED #1330: defer must pause via the shared offline engine helper",
            defer.contains("deferOfflineEngineEnd(callId, accountId)"))
        assertTrue("RED #1330: defer must stash end attribution for the late onCallEnded fallback",
            defer.contains("offlineEndStash[callId] = SipEndRequests.Ended(cause, reasonText, platformEnd)"))
        assertTrue("RED #1330: defer must snapshot history before the local finish clears the call",
            defer.contains("deferredEndHistory[callId] = info"))
        assertTrue("RED #1330: defer must finish the UI/connection locally at once (screen closes now)",
            defer.contains("finishSipEndLocally(callId, cause, reasonText)"))
        assertTrue("RED #1330: defer must report it owned the end", defer.contains("return true"))

        // No engine release on the dead socket: the dialog survives until re-registration.
        assertFalse("RED #1330: offline defer body must not call owner.hangup (releases dialog before retry)",
            defer.contains(".hangup("))
        assertFalse("RED #1330: offline defer body must not terminate the engine call",
            defer.contains(".terminate("))
        assertFalse("RED #1330: offline defer body must not decline the engine call",
            defer.contains(".decline("))

        // The shared helper pauses capture/egress (mic stops) and asks for a
        // registration proof, but still sends no BYE/terminate.
        val helper = mustSection(
            coord,
            "private fun deferOfflineEngineEnd(",
            "private fun onSipMediaConnectionLost(",
            "RED #1330: shared deferOfflineEngineEnd() helper is missing"
        )
        assertTrue("RED #1330: helper must pause the engine call locally (stops capture/egress/mic)",
            helper.contains("engine?.setHold(callId, true)"))
        assertTrue("RED #1330: helper must request a registration proof before the refresh send",
            helper.contains("engine?.refreshRegistrations()"))
        assertTrue("RED #1330: helper must stamp the proof-pending flag before the refresh",
            helper.contains("refreshProofPending[acct] = true"))
        assertFalse("RED #1330: pause helper must not hangup/terminate (BYE waits for registration)",
            helper.contains(".hangup(") || helper.contains(".terminate("))

        // finishSipEndLocally clears the active call (UI close) and stops the
        // media watchdog + recording for that call (mic/capture teardown).
        val finish = sectionOrNull(coord, "private fun finishSipEndLocally(", "private fun writeDeferredEndHistoryRow(")
        assertTrue("RED #1330: finishSipEndLocally must clear the active call so the screen closes",
            finish != null && finish.contains("clearSipActiveCall(callId)"))
        val clear = sectionOrNull(coord, "private fun clearSipActiveCall(callKey: String) {", "private fun stopSipRecordingForCallEnd")
        // stopSipRecordingForCallEnd is called inside clearSipActiveCall; pin via full source ordering.
        val clearAt = coord.indexOf("private fun clearSipActiveCall(callKey: String) {")
        assertTrue(clearAt >= 0)
        val stopRecAt = coord.indexOf("stopSipRecordingForCallEnd(callKey)", clearAt)
        val stopWatchAt = coord.indexOf("if (mediaWatchdogKey == callKey) stopMediaWatchdog()", clearAt)
        assertTrue("RED #1330: clearing the call must stop its recording/mic capture", stopRecAt > clearAt)
        assertTrue("RED #1330: clearing the call must stop its media watchdog", stopWatchAt > clearAt)
    }

    // ---- Pin 2 + 7: defer only for answered, non-emergency SIP calls on a proven-dead transport; online End unchanged ----

    @Test
    fun deferGateRequiresAnsweredNonEmergencySipCallAndDeadTransport() {
        val defer = mustSection(
            coord,
            "private fun offlineEndDeferred(",
            "private fun networkAvailable(",
            "RED #1330: offlineEndDeferred() gate is missing"
        )
        // Answered active/held calls only (ringing declines / never-connected outgoing stay immediate).
        assertTrue("RED #1330: gate must restrict defer to ACTIVE/ON_HOLD answered calls",
            defer.contains("info.phase == CallPhase.ACTIVE || info.phase == CallPhase.ON_HOLD"))
        assertTrue("RED #1330: non-answered calls must not defer", defer.contains("if (!answered) return false"))
        // Emergency is never delayed by the offline deferral.
        assertTrue("RED #1330: emergency calls must bypass the offline defer (not delayed)",
            defer.contains("if (!mayAppEndCall(info)) return false"))
        // SIP line only.
        assertTrue("RED #1330: defer applies to SIP call ids/accounts only",
            defer.contains("(info.lineId as? CallLineId.Sip)?.accountId ?: return false"))
        // Real network state first, then the freshness-aware transport proof.
        assertTrue("RED #1369: gate must evaluate the all-network snapshot",
            defer.contains("val networkChecks = networkSnapshot()") &&
                defer.contains("val networkUp = networkAvailable(networkChecks)"))
        // The exact composition: real network state AND a fresh server-answered
        // registration. network state alone, or a stale REGISTERED snapshot alone,
        // must not be enough to call the transport alive (#1330 spec item 3).
        assertTrue("RED #1330: transportAlive must be networkUp AND transportCountsAlive",
            defer.contains("val transportAlive = networkUp &&") &&
                defer.contains("SipCallTransitions.transportCountsAlive("))
        assertTrue("RED #1330: a proven-alive transport must NOT defer (online End stays on the fast path)",
            defer.contains("if (transportAlive) return false"))

        val networkCheck = mustSection(
            coord,
            "private fun networkSnapshot()",
            "private fun writeOfflineEndRow(",
            "RED #1330: networkSnapshot() must inspect available networks"
        )
        assertTrue("RED #1330: network snapshot must inspect all networks and their capabilities",
            networkCheck.contains("cm.allNetworks.mapNotNull") &&
                networkCheck.contains("cm.getNetworkCapabilities(network) ?: return@mapNotNull null"))
        assertTrue("RED #1369: online requires a non-VPN network with NET_CAPABILITY_INTERNET",
            coord.contains("private fun networkAvailable(): Boolean = hasNonVpnInternetNetwork(networkSnapshot())") &&
                coord.contains("hasNonVpnInternetNetwork(networks)"))
        assertTrue("RED #1330: networkAvailable() must read CONNECTIVITY_SERVICE",
            coord.contains("Context.CONNECTIVITY_SERVICE"))
    }

    @Test
    fun onlineEndRemainsImmediateWithNoDeferralSideEffects() {
        // When the transport is alive the defer branch returns false BEFORE any
        // record/pause/stash/finish side effect, so requestSipEnd runs the same
        // sipEnds.request path as today (no added latency for online End).
        val defer = mustSection(
            coord,
            "private fun offlineEndDeferred(",
            "private fun networkAvailable(",
            "RED #1330: offlineEndDeferred() is missing; cannot prove online End is unchanged"
        )
        val aliveReturn = defer.indexOf("if (transportAlive) return false")
        val recordIdx = defer.indexOf("pendingByes.record(")
        val pauseIdx = defer.indexOf("deferOfflineEngineEnd(")
        val finishIdx = defer.indexOf("finishSipEndLocally(")
        assertTrue("RED #1330: transport-alive early return must exist", aliveReturn >= 0)
        assertTrue("RED #1330: alive return must precede recording the owed end", aliveReturn < recordIdx)
        assertTrue("RED #1330: alive return must precede the engine pause", aliveReturn < pauseIdx)
        assertTrue("RED #1330: alive return must precede the local finish", aliveReturn < finishIdx)

        // requestSipEnd still has the unchanged normal send/finish path after the gate.
        val req = sectionOrNull(coord, "private fun requestSipEnd(", "private fun telecomOracleMuted(")
        assertTrue(req != null)
        req!!
        assertTrue("normal path must still send hangup/decline through sipEnds.request",
            req.contains("sipEnds.request("))
        assertTrue("normal send must decline REJECTED and hangup otherwise",
            req.contains("if (cause == DisconnectCause.REJECTED) owner.decline(callId) else owner.hangup(callId)"))
        val finish = sectionOrNull(req, "finish = {", "reasonText = reasonText,")
        assertTrue("normal path must still provide a finish callback", finish != null)
        finish!!
        assertTrue("confirmed local finish must clear its ringing-limit marker",
            finish.contains("firedRingingLimitKeys.remove(callId)"))
        assertTrue("normal path must still finish locally via finishSipEndLocally",
            finish.contains("finishSipEndLocally(callId, cause, reasonText)"))
    }

    // ---- Pin: after reconnect + REGISTER, exactly one BYE, single-shot, far leg clears; REJECTED retries decline ----

    @Test
    fun owedByeIsSentExactlyOnceAfterReregisterAndClearsFarLeg() {
        // Registration proof / fresh transition flushes the owed BYE.
        assertTrue("RED #1330: a fresh REGISTERED+answered transition must retry pending BYEs",
            coord.contains("scope.launch { retryPendingByes(status.accountId) }"))
        assertTrue("RED #1330: a server-answered refresh proof must also retry pending BYEs",
            coord.contains("sip_bye_refresh_proof"))

        val retry = mustSection(
            coord,
            "private fun attemptPendingBye(",
            "private fun retryExpiredByes(",
            "RED #1330: attemptPendingBye/retryPendingByes retry path is missing"
        )
        // dueForRegistration is single-shot (debt removed on flush); the loop attempts each due id once.
        assertTrue("RED #1330: retry must flush due ids via dueForRegistration",
            retry.contains("pendingByes.dueForRegistration(accountId, SystemClock.elapsedRealtime())") ||
                coord.contains("pendingByes.dueForRegistration(accountId, SystemClock.elapsedRealtime())"))
        assertTrue("RED #1330: retry must attempt each due call", retry.contains("attemptPendingBye(callId)"))
        // Dialog already gone (far leg cleared / no call): discharge, do not re-send.
        assertTrue("RED #1330: a gone dialog must confirmDone without another BYE (sip_bye_retry_no_call)",
            retry.contains("sip_bye_retry_no_call") && retry.contains("pendingByes.confirmDone(callId)"))
        // Accepted hangup discharges the debt exactly once.
        assertTrue("RED #1330: an accepted hangup must confirmDone (no second BYE)",
            retry.contains("owner.hangup(callId)") && retry.contains("sip_bye_retry_sent"))
        // Refused attempt re-arms for the next registration instead of vanishing.
        assertTrue("RED #1330: a refused retry must deferRetry for the next registration",
            retry.contains("pendingByes.deferRetry(callId, SystemClock.elapsedRealtime())"))
        // #1330: a REJECTED (decline) owed end must retry as decline, not hangup.
        assertTrue("RED #1330: retry must read the owed cause",
            retry.contains("val owedCause = pendingByes.causeOf(callId)"))
        assertTrue("RED #1330: REJECTED owed end must retry with owner.decline",
            retry.contains("if (owedCause == DisconnectCause.REJECTED)") && retry.contains("owner.decline(callId)"))

        // Tracker: cause is recorded and due-for-registration is single-shot.
        assertTrue("RED #1330: PendingBye Pending must carry the end cause",
            bye.contains("val cause: Int = DisconnectCause.ERROR"))
        assertTrue("RED #1330: record must accept the end cause",
            bye.contains("fun record(callId: String, accountId: String, nowMs: Long, cause: Int)"))
        assertTrue("RED #1330: tracker must expose causeOf for the retry decline/hangup choice",
            bye.contains("fun causeOf(callId: String)"))
        val due = sectionOrNull(bye, "fun dueForRegistration(", "fun confirmDone(")
        assertTrue("RED #1330: dueForRegistration must remove the debt (single-shot flush)",
            due != null && due.contains("pending.remove(id)"))
        assertTrue("RED #1330: retry window must bound the owed BYE (600 s)",
            bye.contains("const val WINDOW_MS = 600_000L"))
    }

    // ---- Pin 5: history is a normal ended call for user End; no "Connection lost"; late callback writes one row ----

    @Test
    fun offlineUserEndWritesNormalHistoryRowWithoutConnectionLost() {
        val row = mustSection(
            coord,
            "private fun writeOfflineEndRow(",
            "private fun requestSipEnd(",
            "RED #1330: writeOfflineEndRow() is missing — offline user End would leave no history row"
        )
        // User LOCAL / REJECTED end is a normal local end, not a media-loss failure.
        // #833 R2: a platform/Telecom-caused disconnect must not be classified as our own hangup.
        assertTrue("RED #1330: offline user end must classify as locally ended for LOCAL/REJECTED (unless platformEnd)",
            row.contains("val locallyEnded = !platformEnd && (cause == DisconnectCause.LOCAL || cause == DisconnectCause.REJECTED)"))
        assertTrue("RED #1330: offline row must read platformEnd from stashed end",
            row.contains("val platformEnd = ended?.platformEnd == true"))
        assertTrue("RED #1330: offline user end must NOT be flagged mediaLost (no Connection lost row)",
            row.contains("mediaLost = false"))
        assertFalse("RED #1330: offline user row must not use the media-lost/ERROR classification",
            row.contains("mediaLost = true"))
        assertTrue("RED #1330: row must pass the recorded disconnect cause through",
            row.contains("disconnectCause = cause"))
        assertTrue("RED #1330: row must use the snapshot line label",
            row.contains("accountLabel = snap.lineLabel"))
        assertTrue("RED #1330: row must consume the stashed snapshot exactly once",
            row.contains("deferredEndHistory.remove(callId)"))

        // The late engine onCallEnded (no active call after local finish) falls back to the
        // stashed attribution and writes the row; it must not double-write via sipEnds.
        assertTrue("RED #1330: onCallEnded must fall back to the offline stashed end attribution",
            coord.contains("?: offlineEndStash.remove(callKey)"))
        // Unique anchor: the onCallEnded no-active-call branch (the bare
        // "val info = _sipActiveCall.value" start is ambiguous — it appears in
        // many functions and the first match would span an unrelated region).
        val noActive = sectionOrNull(
            coord,
            "if (info == null || info.callId != callKey) {",
            "stopCustomRingbackIfCellularIdle()"
        )
        assertTrue("RED #1330: the no-active-call late callback must write the offline end row",
            noActive != null && noActive.contains("writeOfflineEndRow(callKey, pendingEnd)"))
    }

    // ---- Pin 2/6: auto watchdog end uses the same deferred path; emergency is never auto-ended ----

    @Test
    fun watchdogAutoEndUsesSharedDeferredPathAndSkipsEmergency() {
        // The media watchdog only ends a confirmed-loss call when the app may end it
        // (never emergency); otherwise it keeps the call and resets the health monitor.
        val tick = mustSection(
            coord,
            "private fun tickMediaWatchdog(callKey: String): Boolean {",
            "private fun onSipMediaConnectionLost(info: UnifiedCallInfo) {",
            "RED #1330: tickMediaWatchdog CONFIRMED_CONNECTION_LOSS branch is missing"
        )
        assertTrue("RED #1330: watchdog must guard auto end with mayAppEndCall (emergency not ended)",
            tick.contains("if (mayAppEndCall(info)) {") && tick.contains("onSipMediaConnectionLost(info)"))
        assertTrue("RED #1330: emergency loss must keep the call (sip_media_lost_call_kept)",
            tick.contains("sip_media_lost_call_kept"))

        // The media-loss handler shares the same deferred engine path as the user End.
        val lost = mustSection(
            coord,
            "private fun onSipMediaConnectionLost(info: UnifiedCallInfo) {",
            "private fun stopMediaWatchdog()",
            "RED #1330: onSipMediaConnectionLost() handler is missing"
        )
        assertTrue("RED #1330: media-loss end must record the owed BYE", lost.contains("recordPendingBye(info)"))
        assertTrue("RED #1330: media-loss offline branch must reuse the shared deferOfflineEngineEnd path",
            lost.contains("deferOfflineEngineEnd(info.callId, accountId)"))
        assertTrue("RED #1330: media-loss end must write its deferred history row",
            lost.contains("writeDeferredEndHistoryRow(info.callId, lostText)"))
        assertTrue("RED #1330: media-loss end must finish locally now (UI immediate)",
            lost.contains("finishSipEndLocally(info.callId, DisconnectCause.ERROR, lostText)"))
    }

    // ---- Sanity: the source-pin harness resolves the real tree and the #1330 surface is present on this head ----

    @Test
    fun harnessResolvesSourceTreeAndHeadCarriesThe1330Surface() {
        assertTrue("coordinator source must be read from the repo root", coord.contains("class UnifiedCallCoordinator"))
        assertTrue("PendingBye source must be read from the repo root", bye.contains("class PendingByeTracker"))
        // The complete #1330 surface (guards + helpers + stash + retry cause) on PR head.
        listOf(
            "private fun offlineEndDeferred(",
            "private fun networkAvailable(",
            "private fun writeOfflineEndRow(",
            "private fun deferOfflineEngineEnd(",
            "offlineEndStash",
            "if (offlineDefer) return",
            "?: offlineEndStash.remove(callKey)",
            "writeOfflineEndRow(callKey, pendingEnd)",
            "pendingByes.causeOf(callId)",
        ).forEach { anchor ->
            assertTrue("RED #1330: expected coordinator anchor present on head: $anchor", coord.contains(anchor))
        }
        listOf(
            "val cause: Int = DisconnectCause.ERROR",
            "fun causeOf(callId: String)",
            "fun record(callId: String, accountId: String, nowMs: Long, cause: Int)",
        ).forEach { anchor ->
            assertTrue("RED #1330: expected PendingBye anchor present on head: $anchor", bye.contains(anchor))
        }
        // addSipCallRecord write count: #1227 eighth + #1330 ninth (mirrors SipLineLabelSnapshotWiringTest).
        assertEquals("nine addSipCallRecord writes after #1330", 9,
            Regex("addSipCallRecord\\(").findAll(coord).count())
    }
}
