package org.evensteven.phone.telecom

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 SIM-FOLD ring-regression pins (ed55 wt-base fold, SIM side): the SIM
 * incoming snapshot path must never wait on budget/identity before the snapshot
 * publish, consent gates FIRST so a lookup OFF/unknown/unreadable call builds
 * no LookupBudget and resolves no identityOf (zero pre-ring wait), lookup ON
 * captures the caller identity off the Telecom callback thread with publish
 * already emitted (the capture future is never joined on the callback/UI
 * thread), and the continuation gate discards when the call ended or consent
 * revoked during the async identity fetch (0 GET, no stale verdict).
 *
 * A JVM source regression is used because `CellularCallManager` needs an
 * Android runtime (precedent: CrossTransportCoordinatorOrderingTest); the
 * queued-cancel pins themselves stay covered by ScamCallCheckRepairTest.
 */
class ScamCallCheckSimFoldOrderTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    private fun refreshState(): String =
        source.substringAfter("private fun refreshState(").substringBefore("private fun ringCalls(")

    private fun arm(): String =
        source.substringAfter("private fun armSimScamCheckLookup(").substringBefore("private fun connectedElapsedStampFor(") +
            "\n" + schedule()

    // ES958-RING: the SIM scam-capture scheduling body was extracted from
    // armSimScamCheckLookup into the internal scheduleSimScamCheckLookup seam
    // (arm computes live inputs and delegates). Guard assertions run over the
    // combined arm+schedule text so the original ordering pins are preserved.
    private fun schedule(): String =
        source.substringAfter("internal fun scheduleSimScamCheckLookup(")
            .substringBefore("/** Snapshot of the current SIM line binding")

    @Test
    fun simPublishBeforeArmAndLookupStart() {
        val rs = refreshState()
        assertBefore(rs, "_snapshot.value = CellularCallsSnapshot(", "armSimScamCheckLookup(primary", "snapshot publish before SIM lookup arm")
        assertBefore(rs, "postCellularNotification(primaryInfo)", "armSimScamCheckLookup(primary", "notification before SIM lookup arm")
        assertTrue("publish line itself unchanged", source.contains("_snapshot.value = CellularCallsSnapshot(primary = primaryInfo, secondary = secondaryInfo)"))
    }

    @Test
    fun simConsentGateFirstBeforeBudgetAndIdentity() {
        val fold = arm()
        assertBefore(fold, "ScamCallCheckLineConsent.forLine(", "LookupBudget()", "consent gate before caller budget")
        assertBefore(fold, "ScamCallCheckLineConsent.forLine(", "screeningIdentity(", "consent gate before identityOf")
        assertBefore(fold, "LineLookupConsent.ENABLED", "ScamCallCheckLookups.start(", "consent verdict before lookup start")
    }

    @Test
    fun simOffUnknownUnreadableBranchZeroWait() {
        val fold = schedule()
        val offBranch = fold.substringAfter("} else {").substringBefore("ScamCallCheckLookups.start(")
        assertTrue("off branch present", offBranch.isNotBlank())
        assertFalse("off branch must build no LookupBudget", offBranch.contains("LookupBudget()"))
        assertFalse("off branch must resolve no identityOf", offBranch.contains("screeningIdentity("))
        assertFalse("off branch must not touch saved contacts", offBranch.contains("CallerIdentity.Saved"))
    }

    @Test
    fun simConsentedBranchCapturesAsyncOffCallbackThread() {
        val fold = arm()
        val onBranch = fold.substringAfter("if (sccConsented) {").substringBefore("} else {")
        assertTrue("consented branch captures identity off the callback thread", onBranch.contains("CompletableFuture.supplyAsync"))
        assertTrue("consented branch keeps the bounded caller budget", onBranch.contains("LookupBudget()"))
        assertTrue("consented branch resolves identityOf inside the capture", onBranch.contains("resolveIdentity()"))
        assertTrue("arm supplies the real identity resolver", fold.contains("screeningIdentity(context, sccNumber)"))
        assertTrue("capture runs on the capture executor", fold.contains("executor = sccCaptureExecutor"))
        assertFalse("the capture future is never joined on the callback/UI thread", fold.contains(".get("))
        assertFalse("no blocking join on the arm path", arm().contains("future.get()"))
    }

    @Test
    fun simAsyncFetchGateDiscardsEndedRevokedZeroGet() {
        val fold = arm()
        val continuation = fold.substringAfter("whenCompleteAsync")
        assertBefore(continuation, "stillRingingNow", "ScamCallCheckLookups.start(", "ended gate before lookup start")
        assertBefore(continuation, "consentStill", "ScamCallCheckLookups.start(", "revoked gate before lookup start")
        assertTrue("ended gate checks the ringing phase", fold.contains("mapPhase(call.stateCompat()) == CallPhase.INCOMING"))
        assertTrue("revoked gate re-reads consent", fold.contains("ScamCallCheckLineConsent.forLine("))
        assertBefore(continuation, "consentStillForCurrentLine(current.lineKey)", "ScamCallCheckLookups.start(", "live consent re-read invoked before lookup start")
        assertTrue("live re-read delegate reads current config at invocation", fold.contains("consentStillForCurrentLine = { lineKey ->") && fold.contains("settingsRepository.current.screeningConfig"))
        assertTrue("fetch-time stillRinging gate kept", fold.contains("stillRinging = stillRinging"))
    }

    @Test
    fun simQueuedCancelPinsIntactAtFetch() {
        val lookups = listOf(
            File("src/main/java/org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt"),
            File("app/src/main/java/org/evensteven/phone/scamcallcheck/ScamCallCheckLookups.kt")
        ).first { it.exists() }.readText()
        assertTrue("fetch rechecks generation+consent+ringing before the GET", lookups.contains("consentStill(resolvedConsentLine(callId) ?: consentLine) && gateStillCurrent(callId, stillRinging)"))
        assertTrue("gate still requires started+ringing", lookups.contains("gate != null && gate.started && gate.ringing"))
    }
}
