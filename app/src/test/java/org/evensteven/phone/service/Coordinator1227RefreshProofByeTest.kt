package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1227 coordinator contract tests (PR #1305 / head 4dd1f84d).
 *
 * The coordinator needs an Android runtime and this module only ships JUnit
 * for host tests (precedent: CrossTransportCoordinatorOrderingTest,
 * SipMuteSync599Test), so the coordinator wiring is pinned by deterministic
 * source regressions over UnifiedCallCoordinator.kt. The pure PendingByeTracker
 * (same package, internal) runs behaviourally to pin single-shot / bounded
 * expiry semantics. Four tests, one per wanted behaviour:
 *
 *  1. send-time Refreshing (REGISTERED answered=false) after refreshRegistrations()
 *     sends NO BYE and discharges nothing;
 *  2. server-answered Ok after that request sends exactly one BYE;
 *  3. Refreshing -> Failed -> later Ok sends exactly one BYE, only at Ok;
 *  4. no Ok within the window: expiry refusals count failures, bounded at >=3
 *     then honest giveup log `sip_bye_retry_expired_giveup` (no infinite reschedule).
 */
class Coordinator1227RefreshProofByeTest {

    private val repoRoot: File by lazy {
        var dir = File("").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            dir = dir.parentFile ?: error("settings.gradle.kts not found from ${File("").absolutePath}")
        }
        dir
    }

    private val coordinatorSource: String by lazy {
        File(repoRoot, "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt").readText()
    }

    /** End index (exclusive) of the balanced `{...}` block whose opening brace is at [open]. */
    private fun balancedBlockEnd(src: String, open: Int): Int {
        assertTrue("expected '{' at $open", src.getOrNull(open) == '{')
        var depth = 0
        var i = open
        var inString = false
        var inRaw = false
        var inLineComment = false
        var inBlockComment = false
        while (i < src.length) {
            val c = src[i]
            val n = if (i + 1 < src.length) src[i + 1] else '\u0000'
            if (inLineComment) {
                if (c == '\n') inLineComment = false
                i++
                continue
            }
            if (inBlockComment) {
                if (c == '*' && n == '/') {
                    inBlockComment = false
                    i += 2
                    continue
                }
                i++
                continue
            }
            if (inRaw) {
                if (c == '"' && n == '"' && i + 2 < src.length && src[i + 2] == '"') {
                    inRaw = false
                    i += 3
                    continue
                }
                i++
                continue
            }
            if (inString) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '"') inString = false
                i++
                continue
            }
            when {
                c == '/' && n == '/' -> {
                    inLineComment = true
                    i += 2
                }
                c == '/' && n == '*' -> {
                    inBlockComment = true
                    i += 2
                }
                c == '"' && n == '"' && i + 2 < src.length && src[i + 2] == '"' -> {
                    inRaw = true
                    i += 3
                }
                c == '"' -> {
                    inString = true
                    i++
                }
                c == '\'' -> {
                    i++
                    if (i < src.length && src[i] == '\\') i++
                    if (i < src.length) i++
                }
                c == '{' -> {
                    depth++
                    i++
                }
                c == '}' -> {
                    depth--
                    i++
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        error("unbalanced braces from offset $open")
    }

    private fun blockStartingAt(src: String, start: Int): String {
        val open = src.indexOf('{', start)
        assertTrue("missing block after offset $start", open >= 0)
        return src.substring(open, balancedBlockEnd(src, open))
    }

    private fun extractFunction(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("missing function: $signature", start >= 0)
        val open = src.indexOf('{', start)
        assertTrue("missing body for: $signature", open >= 0)
        return src.substring(start, balancedBlockEnd(src, open))
    }

    /** Header (condition) of an `if` starting at [start], up to its opening brace. */
    private fun ifHeader(src: String, start: Int): String {
        val open = src.indexOf('{', start)
        assertTrue("missing if block after offset $start", open >= 0)
        return src.substring(start, open)
    }

    private fun assertBefore(haystack: String, first: String, second: String, label: String) {
        val a = haystack.indexOf(first)
        val b = haystack.indexOf(second)
        assertTrue("$label: missing '$first'", a >= 0)
        assertTrue("$label: missing '$second'", b >= 0)
        assertTrue("$label: '$first' must precede '$second'", a < b)
    }

    // ------------------------------------------------------------------ 1

    @Test
    fun refreshingSendTimeRegisteredAnsweredFalse_sendsNoByeAndDischargesNothing() {
        val onReg = extractFunction(coordinatorSource, "override fun onRegistrationChanged(status: AccountStatus)")

        // Both retry launch sites exist, and each must sit inside an answered=true guard.
        val intoIdx = onReg.indexOf("if (status.state == RegistrationState.REGISTERED")
        assertTrue("transition-INTO-REGISTERED branch present", intoIdx >= 0)
        val intoHeader = ifHeader(onReg, intoIdx)
        assertTrue(
            "transition-INTO retry must require not-previously-server-said REGISTERED and server answered=true; header:\n$intoHeader",
            intoHeader.contains("status.answered") &&
                (intoHeader.contains("previousState != RegistrationState.REGISTERED") ||
                    intoHeader.contains("!(previousState == RegistrationState.REGISTERED && previousAnswered)"))
        )
        val intoBlock = blockStartingAt(onReg, intoIdx)
        assertTrue("answered transition launches retryPendingByes", intoBlock.contains("retryPendingByes(status.accountId)"))

        val proofIdx = onReg.indexOf("if (proofPending")
        assertTrue("refresh-proof branch present", proofIdx >= 0)
        val proofHeader = ifHeader(onReg, proofIdx)
        assertTrue(
            "refresh-proof retry must require REGISTERED and server answered=true; header:\n$proofHeader",
            proofHeader.contains("status.state == RegistrationState.REGISTERED") &&
                proofHeader.contains("status.answered")
        )
        val proofBlock = blockStartingAt(onReg, proofIdx)
        assertTrue("proof branch logs the proof", proofBlock.contains("onSipLog(\"sip_bye_refresh_proof\")"))
        assertTrue("proof branch launches retryPendingByes", proofBlock.contains("retryPendingByes(status.accountId)"))
        assertBefore(
            proofBlock,
            "SystemClock.elapsedRealtime() >= requestedAt",
            "refreshProofPending.remove",
            "answered Ok proof only discharges its proof flag after the request stamp check"
        )

        // No retry/BYE side effect may hang off onRegistrationChanged outside those guarded blocks.
        val outsideGuards = onReg.replace(intoBlock, "").replace(proofBlock, "")
        assertFalse(
            "onRegistrationChanged must not call retryPendingByes outside answered guards",
            outsideGuards.contains("retryPendingByes(")
        )
        assertFalse("onRegistrationChanged must not discharge debt directly", onReg.contains("confirmDone"))
        assertFalse("onRegistrationChanged must not call hangup directly", onReg.contains("hangup("))

        // The refresh-proof request stamps are written BEFORE refreshRegistrations() is sent,
        // so a quick send-time REGISTERED callback cannot slip past the proof window.
        val requestedAt = coordinatorSource.indexOf("refreshProofRequestedAtMs[acct] = SystemClock.elapsedRealtime()")
        val pendingSet = coordinatorSource.indexOf("refreshProofPending[acct] = true")
        val refreshSend = coordinatorSource.indexOf("engine?.refreshRegistrations()", maxOf(requestedAt, 0))
        assertTrue("refresh proof requested stamp present", requestedAt >= 0)
        assertTrue("refresh proof pending flag present", pendingSet >= 0)
        assertTrue("refreshRegistrations() send present after stamps", refreshSend > pendingSet)
        assertTrue("stamps precede refreshRegistrations()", requestedAt < pendingSet && pendingSet < refreshSend)

        // Behavioural companion: the debt is still owed and untouched until an Ok proof.
        val tracker = PendingByeTracker()
        tracker.record("call-1227-refreshing", "acct-1227-refresh", nowMs = 1_000L)
        assertTrue(
            "send-time Refreshing (answered=false) must discharge nothing",
            tracker.hasPending("call-1227-refreshing")
        )
        assertEquals(0, tracker.failureCount("call-1227-refreshing"))
        tracker.confirmDone("call-1227-refreshing")
    }

    // ------------------------------------------------------------------ 2

    @Test
    fun serverAnsweredOkAfterRefresh_sendsExactlyOneBye() {
        val onReg = extractFunction(coordinatorSource, "override fun onRegistrationChanged(status: AccountStatus)")
        val proofIdx = onReg.indexOf("if (proofPending")
        assertTrue("refresh-proof branch present", proofIdx >= 0)
        val proofHeader = ifHeader(onReg, proofIdx)
        assertTrue(
            "refresh-proof branch must require server answered Ok",
            proofHeader.contains("status.answered")
        )
        val proofBlock = blockStartingAt(onReg, proofIdx)
        assertTrue("proof branch clears pending proof flag", proofBlock.contains("refreshProofPending.remove(status.accountId)"))
        assertTrue("proof branch clears request stamp", proofBlock.contains("refreshProofRequestedAtMs.remove(status.accountId)"))
        assertTrue("proof branch logs sip_bye_refresh_proof", proofBlock.contains("onSipLog(\"sip_bye_refresh_proof\")"))
        assertEquals(
            "proof branch launches exactly one retry",
            1,
            Regex("""retryPendingByes\(status\.accountId\)""").findAll(proofBlock).count()
        )

        // The retry path issues one engine hangup per due debt and discharges only on acceptance.
        val retry = extractFunction(coordinatorSource, "private fun retryPendingByes(accountId: String)")
        assertTrue(retry.contains("pendingByes.dueForRegistration(accountId, SystemClock.elapsedRealtime())"))
        assertTrue("retry attempts each due call once", retry.contains("for (callId in due) attemptPendingBye(callId)"))

        val attempt = extractFunction(coordinatorSource, "private fun attemptPendingBye(callId: String): Boolean")
        assertEquals(
            "one BYE/hangup call per attempt",
            1,
            Regex("""owner\.hangup\(callId\)""").findAll(attempt).count()
        )
        assertTrue("accepted hangup discharges the debt", attempt.contains("pendingByes.confirmDone(callId)"))
        assertTrue("accepted hangup logs sip_bye_retry_sent", attempt.contains("onSipLog(\"sip_bye_retry_sent\")"))
        assertTrue("refused hangup re-arms via deferRetry", attempt.contains("pendingByes.deferRetry(callId, SystemClock.elapsedRealtime())"))

        // Behavioural companion: both answered guards (transition-INTO and refresh-proof)
        // can launch retry for the same Ok; the tracker's single-shot due list still
        // yields exactly one BYE attempt.
        val tracker = PendingByeTracker()
        tracker.record("call-1227-ok", "acct-1227-ok", nowMs = 2_000L)
        val firstLaunch = tracker.dueForRegistration("acct-1227-ok", nowMs = 3_000L)
        val secondLaunch = tracker.dueForRegistration("acct-1227-ok", nowMs = 3_001L)
        assertEquals("Ok proof makes the debt due once", listOf("call-1227-ok"), firstLaunch)
        assertTrue("concurrent/duplicate Ok retry launch finds nothing to BYE again", secondLaunch.isEmpty())
        tracker.confirmDone("call-1227-ok")
        assertFalse(tracker.hasPending("call-1227-ok"))
        assertFalse("accepted BYE is not re-armed", tracker.deferRetry("call-1227-ok", nowMs = 3_002L))
    }

    // ------------------------------------------------------------------ 3

    @Test
    fun refreshingThenFailedThenOk_sendsExactlyOneByeOnlyAtOk() {
        val onReg = extractFunction(coordinatorSource, "override fun onRegistrationChanged(status: AccountStatus)")

        // The proof flag and request stamp are cleared in exactly one place in the whole file,
        // inside the answered Ok proof branch. Refreshing/Failed therefore leave them pending.
        assertEquals(
            "refreshProofPending.remove appears exactly once (answered Ok proof branch)",
            1,
            Regex("""refreshProofPending\.remove\(""").findAll(coordinatorSource).count()
        )
        assertEquals(
            "refreshProofRequestedAtMs.remove appears exactly once (answered Ok proof branch)",
            1,
            Regex("""refreshProofRequestedAtMs\.remove\(""").findAll(coordinatorSource).count()
        )
        val proofIdx = onReg.indexOf("if (proofPending")
        assertTrue("refresh-proof branch present", proofIdx >= 0)
        val proofHeader = ifHeader(onReg, proofIdx)
        assertTrue(
            "proof branch requires REGISTERED + answered Ok before clearing proof and retrying",
            proofHeader.contains("status.state == RegistrationState.REGISTERED") &&
                proofHeader.contains("status.answered")
        )
        val proofBlock = blockStartingAt(onReg, proofIdx)
        assertTrue("proof pending flag is cleared only in answered Ok proof branch",
            proofBlock.contains("refreshProofPending.remove(status.accountId)"))
        assertTrue("proof request stamp is cleared only in answered Ok proof branch",
            proofBlock.contains("refreshProofRequestedAtMs.remove(status.accountId)"))

        // lastRegisteredTransitionMs is stamped in exactly the two answered-guarded branches.
        val intoIdx = onReg.indexOf("if (status.state == RegistrationState.REGISTERED")
        assertTrue("transition-INTO branch present", intoIdx >= 0)
        val intoBlock = blockStartingAt(onReg, intoIdx)
        val intoOpen = onReg.indexOf('{', intoIdx)
        val intoRange = intoOpen until balancedBlockEnd(onReg, intoOpen)
        val proofOpen = onReg.indexOf('{', proofIdx)
        val proofRange = proofOpen until balancedBlockEnd(onReg, proofOpen)
        val stampMatches = Regex("""lastRegisteredTransitionMs\[status\.accountId\] = SystemClock\.elapsedRealtime\(\)""")
            .findAll(onReg).toList()
        assertEquals("lastRegisteredTransitionMs stamped at both answered transitions/proofs", 2, stampMatches.size)
        stampMatches.forEachIndexed { i, match ->
            val offset = match.range.first
            val insideInto = offset in intoRange
            val insideProof = offset in proofRange
            assertTrue(
                "stamp site $i must sit inside an answered=true guard (transition-INTO or proof); offset=$offset",
                (insideInto || insideProof) &&
                    if (insideInto) ifHeader(onReg, intoIdx).contains("status.answered")
                    else ifHeader(onReg, proofIdx).contains("status.answered")
            )
        }

        // Refreshing (REGISTERED answered=false) and Failed (ERROR) cannot reach retryPendingByes:
        // the only two call sites are inside guarded blocks.
        val outsideGuards = onReg.replace(intoBlock, "").replace(proofBlock, "")
        assertFalse("no unguarded retryPendingByes call", outsideGuards.contains("retryPendingByes("))

        // Behavioural companion: the debt survives Refreshing and Failed untouched and is
        // sent exactly once when Ok finally arrives (even if both guarded branches launch).
        val tracker = PendingByeTracker()
        tracker.record("call-1227-rfo", "acct-1227-rfo", nowMs = 10_000L)
        // Refreshing / Failed do not call dueForRegistration (proven above): debt stays.
        assertTrue("debt survives Refreshing then Failed", tracker.hasPending("call-1227-rfo"))
        assertEquals(0, tracker.failureCount("call-1227-rfo"))
        // Later Ok arrives with previousState != REGISTERED -> both guarded branches launch.
        val okFirst = tracker.dueForRegistration("acct-1227-rfo", nowMs = 20_000L)
        val okSecond = tracker.dueForRegistration("acct-1227-rfo", nowMs = 20_001L)
        assertEquals("first BYE attempt happens only at Ok", listOf("call-1227-rfo"), okFirst)
        assertTrue("second guarded launch at the same Ok does not BYE twice", okSecond.isEmpty())
        tracker.confirmDone("call-1227-rfo")
        assertFalse(tracker.hasPending("call-1227-rfo"))
        assertEquals(0, tracker.failureCount("call-1227-rfo"))
    }

    // ------------------------------------------------------------------ 4

    @Test
    fun noOkWithinWindow_expiryBoundedRetriesThenHonestGiveup() {
        val expiry = extractFunction(coordinatorSource, "private fun retryExpiredByes(nowMs: Long)")
        assertTrue(
            "expiry scans pending debts past deadline",
            expiry.contains("pendingByes.allPending().filter { pendingByes.pastDeadline(it, nowMs) }")
        )
        assertTrue("accepted/no-call attempt stops further expiry work", expiry.contains("if (attemptPendingBye(callId)) continue"))
        assertTrue("expiry reads the failed-attempt count", expiry.contains("val failures = pendingByes.failureCount(callId)"))

        val giveupIdx = expiry.indexOf("if (failures >= 3)")
        assertTrue(
            "expiry must give up at >= 3 failed attempts (bounded, no infinite reschedule);\n$expiry",
            giveupIdx >= 0
        )
        val giveupBlock = blockStartingAt(expiry, giveupIdx)
        assertTrue("giveup discharges the debt", giveupBlock.contains("pendingByes.confirmDone(callId)"))
        assertTrue("giveup logs honest sip_bye_retry_expired_giveup", giveupBlock.contains("onSipLog(\"sip_bye_retry_expired_giveup\")"))
        assertTrue("giveup continues instead of falling through to extend/reschedule", giveupBlock.contains("continue"))
        assertFalse("giveup block must not extend deadline", giveupBlock.contains("extendDeadline"))
        assertFalse("giveup block must not reschedule", giveupBlock.contains("scope.launch"))

        // Below the bound it extends once and schedules exactly one bounded follow-up;
        // the giveup branch precedes and skips that extend/reschedule.
        val confirmIdx = expiry.indexOf("pendingByes.confirmDone(callId)", giveupIdx)
        val logIdx = expiry.indexOf("onSipLog(\"sip_bye_retry_expired_giveup\")", giveupIdx)
        val extendIdx = expiry.indexOf("pendingByes.extendDeadline(")
        val launchIdx = expiry.indexOf("scope.launch")
        assertTrue("giveup confirm present", confirmIdx > giveupIdx)
        assertTrue("giveup log follows confirm", logIdx > confirmIdx)
        assertTrue("extend exists below bound", extendIdx > logIdx)
        assertTrue("one reschedule exists below bound", launchIdx > extendIdx)
        assertEquals(
            "expiry has exactly one reschedule site",
            1,
            Regex("""scope\.launch""").findAll(expiry).count()
        )
        assertEquals(
            "expiry reschedules itself once per extension",
            1,
            Regex("""retryExpiredByes\(SystemClock\.elapsedRealtime\(\)\)""").findAll(expiry).count()
        )
        assertTrue(
            "extension grant uses EXPIRY_EXTENSION_MS",
            expiry.substring(extendIdx).contains("PendingByeTracker.EXPIRY_EXTENSION_MS")
        )
        assertTrue(
            "extension delay uses EXPIRY_EXTENSION_MS",
            expiry.substring(launchIdx).contains("delay(PendingByeTracker.EXPIRY_EXTENSION_MS)")
        )

        // Behavioural companion (red on the unfixed deferRetry fallback): an expiry
        // refusal on a still-pending debt must count a failure so the >=3 bound is reachable.
        val tracker = PendingByeTracker()
        tracker.record("call-1227-expiry", "acct-1227-expiry", nowMs = 0L)
        var now = PendingByeTracker.WINDOW_MS + 1L
        assertTrue("debt is past the retry window", tracker.pastDeadline("call-1227-expiry", now))

        var attempts = 0
        var extensions = 0
        while (tracker.hasPending("call-1227-expiry")) {
            attempts += 1
            assertTrue("expiry retries must stay bounded (<=3), saw attempt $attempts", attempts <= 3)
            assertTrue("attempt $attempts still at/after expiry", tracker.pastDeadline("call-1227-expiry", now))
            val rearmed = tracker.deferRetry("call-1227-expiry", nowMs = now)
            assertTrue(
                "expiry refusal $attempts must count as a failure: deferRetry must fall back to the " +
                    "still-pending debt (removed-only lookup leaves failures=0 and reschedules forever)",
                rearmed
            )
            val failures = tracker.failureCount("call-1227-expiry")
            assertEquals("failure count increments on each expiry refusal", attempts, failures)
            if (failures >= 3) {
                tracker.confirmDone("call-1227-expiry")
                break
            }
            assertTrue(
                "below the bound the coordinator grants one expiry extension",
                tracker.extendDeadline("call-1227-expiry", now + PendingByeTracker.EXPIRY_EXTENSION_MS)
            )
            extensions += 1
            now += PendingByeTracker.EXPIRY_EXTENSION_MS + 1L
        }
        assertEquals("exactly 3 refused expiry attempts before giveup", 3, attempts)
        assertEquals("exactly 2 extension grants before giveup", 2, extensions)
        assertFalse("giveup discharges the debt (no infinite reschedule)", tracker.hasPending("call-1227-expiry"))
        assertEquals("failure count cleared on discharge", 0, tracker.failureCount("call-1227-expiry"))
        assertFalse("no re-arm after giveup", tracker.deferRetry("call-1227-expiry", nowMs = now))
    }

    @Test
    fun owedByeOfOldCallEndsOnlyOldCallId_newActiveCallSameLineUntouched() {
        val coord = coordinatorSource
        val retry = extractFunction(coord, "private fun retryPendingByes(accountId: String)")
        // the retry iterates exactly the due (owed) call ids.
        assertTrue("retry loops the due ids", retry.contains("for (callId in due) attemptPendingBye(callId)"))
        val attempt = extractFunction(coord, "private fun attemptPendingBye(callId: String)")
        assertTrue("hangup only the owed callId", attempt.contains("owner.hangup(callId)"))
        assertTrue("no other hangup in retry", !retry.contains("hangup("))
        // tracker-level: a second active call (same line/number, its own id) is never recorded owed.
        val tracker = PendingByeTracker()
        tracker.record("old-call", "acct-1", nowMs = 0L)
        assertEquals(listOf("old-call"), tracker.dueForRegistration("acct-1", 30_000L))
        assertFalse("new active call not owed", tracker.hasPending("new-call"))
        tracker.confirmDone("old-call")
    }

    @Test
    fun engineNullBetweenDueAndRetryRearmsDebt_noOrphan() {
        val coord = coordinatorSource
        val attempt = extractFunction(coord, "private fun attemptPendingBye(callId: String)")
        // owner null: re-arm before returning false (review b orphan).
        assertTrue(attempt.contains("pendingByes.deferRetry(callId, SystemClock.elapsedRealtime())"))
        assertTrue(attempt.contains("sip_bye_retry_refused_engine_gone"))
        assertTrue(attempt.contains("sip_bye_retry_refused_probe_error"))
        // tracker-level: due moves pending->removed; deferRetry re-arms from removed.
        val tracker = PendingByeTracker()
        tracker.record("orphan-call", "acct-1", nowMs = 0L)
        assertEquals(listOf("orphan-call"), tracker.dueForRegistration("acct-1", 10_000L))
        assertFalse(tracker.hasPending("orphan-call"))
        assertTrue(tracker.deferRetry("orphan-call", nowMs = 11_000L))
        assertTrue(tracker.hasPending("orphan-call"))
        tracker.confirmDone("orphan-call")
    }
}
