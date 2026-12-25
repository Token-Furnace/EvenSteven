package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1314 forced test family (consolidated: the rebuild-guard seam tables plus the
 * reconnect-guard source pins; the two families tested the same guard, one
 * family kept - the planner-mandatory syncAccounts remove/re-add-while-call-
 * update-open seam owns the name). Pure seams [churnDeferredWhileCallRunning],
 * [recoveryEligibleWhileUpdateOpen], [registrationReallyBrokenState] and
 * [rebuildDecisionUnderCall]; RED on clean main where the helpers do not exist.
 */
class Linphone1314RebuildGuardTest {

    @Test
    fun liveCallOnLineDefersRebuildWhateverTheDiff() {
        // relay-rotation-only diffs are covered, but so is every other diff:
        // while a call runs the line is never torn down
        assertTrue(churnDeferredWhileCallRunning(true, true, false))
    }

    @Test
    fun guardStaysOffWithoutLiveCallOrMissingLine() {
        assertFalse("no live call: rebuild runs", churnDeferredWhileCallRunning(true, false, false))
        assertFalse("line absent: rebuild runs", churnDeferredWhileCallRunning(false, true, false))
        assertFalse("no stored account: rebuild runs", churnDeferredWhileCallRunning(false, false, false))
    }

    @Test
    fun reallyBrokenLineStillRebuildsUnderLiveCall() {
        assertFalse(
            "a really broken line (Failed) recovers even mid-call",
            churnDeferredWhileCallRunning(true, true, true)
        )
    }

    @Test
    fun recoveryKeepsFailedLinesAndSkipsStillTryingUnderOpenUpdate() {
        // Ok never needs recovery
        assertFalse(recoveryEligibleWhileUpdateOpen(RegState.Ok, true))
        assertFalse(recoveryEligibleWhileUpdateOpen(RegState.Ok, false))
        // Really broken Failed recovers with AND without a call (exception)
        assertTrue(recoveryEligibleWhileUpdateOpen(RegState.Failed, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(RegState.Failed, false))
        // Cleared is excluded only while the update is open (not really broken)
        assertFalse(recoveryEligibleWhileUpdateOpen(RegState.Cleared, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(RegState.Cleared, false))
        // Still-trying lines are excluded only while the update is open
        assertFalse(recoveryEligibleWhileUpdateOpen(RegState.Progress, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(RegState.Progress, false))
        assertFalse(recoveryEligibleWhileUpdateOpen(RegState.Refreshing, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(RegState.Refreshing, false))
        assertFalse(recoveryEligibleWhileUpdateOpen(RegState.None, true))
        assertTrue(recoveryEligibleWhileUpdateOpen(RegState.None, false))
        // Unknown state stays eligible (fail-closed recovery)
        assertTrue(recoveryEligibleWhileUpdateOpen(null, true))
    }

    // ---------------------------------------------------------------- settle (D): Cleared semantics

    @Test
    fun clearedIsCleanUnregisteredNeverReallyBroken() {
        // Decision (#1314 settle D): Cleared = "Unregistration succeeded" - a
        // clean terminal unregister, NOT a failure; really broken is Failed
        // only. Cleared mid-call must never trigger the destructive
        // teardown+rebuild exception (removeAccount itself produces Cleared,
        // so counting it broken would re-arm the churn under the open re-INVITE
        // and open the gate for every line); recovery stays owed outside the
        // guard window (onAppForeground Failed||Cleared main parity untouched).
        assertFalse(registrationReallyBrokenState(RegState.Cleared))
        assertTrue(registrationReallyBrokenState(RegState.Failed))
        assertFalse(registrationReallyBrokenState(RegState.Ok))
        assertFalse(registrationReallyBrokenState(RegState.Progress))
        assertFalse(registrationReallyBrokenState(RegState.None))
        assertFalse(registrationReallyBrokenState(RegState.Refreshing))
        assertFalse(registrationReallyBrokenState(null))
        // the defer exception keys on the same decision: a Cleared line with a
        // live call postpones its rebuild until the call ended, Failed rebuilds
        // at once
        assertTrue(churnDeferredWhileCallRunning(true, true, false))
        assertFalse(churnDeferredWhileCallRunning(true, true, true))
    }

    // ---------------------------------------------------------------- settle (B): tsnet restart during a call

    @Test
    fun tsnetRestartDuringCallRebuildsFailedLineAtOnce() {
        // tsnet restart while a call runs: the relay recreation changed the
        // loopback port, the old port closed, the line concluded Failed. The
        // rebuild is OWED AT ONCE - not postponed until the call ended - through
        // every seam: the syncAccounts defer exception (really broken), the
        // network-return recovery set (Failed eligible mid-update) and the
        // refresh gate (the line carrying the call is really broken, gate true).
        assertFalse(
            "Failed line under a live call rebuilds at once, never postponed",
            churnDeferredWhileCallRunning(accountPresent = true, liveCall = true, reallyBroken = true)
        )
        assertTrue(
            "Failed line stays in the recovery set while the update is open",
            recoveryEligibleWhileUpdateOpen(RegState.Failed, true)
        )
        assertTrue(
            "Failed is really broken",
            registrationReallyBrokenState(RegState.Failed)
        )
    }

    // ---------------------------------------------------------------- settle (C): the gate asks only the line carrying the call

    @Test
    fun hasReallyBrokenAsksOnlyTheLineCarryingTheCall() {
        // A second permanently-failed line (wrong password) must not open the
        // gate for everyone: hasReallyBrokenRegistrations asks ONLY the
        // line(s) carrying the call(s) with an open in-dialog update.
        val idx = engine.indexOf("private fun hasReallyBrokenRegistrations()")
        assertTrue("missing hasReallyBrokenRegistrations", idx >= 0)
        val window = engine.substring(idx, idx + 1600)
        assertTrue(window.contains("accountIdOfCallKey"))
        assertTrue(window.contains("DIALOG_TRANSACTION_OPEN_STATES"))
        assertFalse(window.contains("accounts.entries.any"))
    }

    // ---------------------------------------------------------------- source pins (folded from the reconnect-guard family)

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun syncAccountsAdmittedBranchDefersRebuildWhileCallRunning() {
        val idx = engine.indexOf("is LinphoneAccountGate.Admitted ->")
        assertTrue("missing Admitted branch", idx >= 0)
        val window = engine.substring(idx, idx + 4200)
        assertTrue(window.contains("lineHasLiveCall(acc.id)"))
        assertTrue(window.contains("registrationReallyBroken(acc.id)"))
        assertTrue(window.contains("pendingRebuilds.add(acc.id)"))
        val guardAt = window.indexOf("lineHasLiveCall(acc.id)")
        val removeAt = window.indexOf("removeAccount(acc.id)", guardAt)
        assertTrue("guard must precede removeAccount", guardAt >= 0 && removeAt > guardAt)
        assertTrue(window.contains("registrationFields[acc.id] == verdict.registrationFields"))
    }

    @Test
    fun onNetworkAvailableExcludesStillTryingWhileCallUpdateOpenAndKeepsFailed() {
        val idx = engine.indexOf("override fun onNetworkAvailable()")
        assertTrue("missing onNetworkAvailable", idx >= 0)
        val window = engine.substring(idx, idx + 2600)
        assertTrue(engine.contains("REG_TRANSITIONING_STATES"))
        assertTrue(window.contains("val updateOpen = callUpdateOpen()"))
        assertTrue(window.contains("onTransportRecovery(meta)"))
        assertTrue(window.contains("core.refreshRegisters()"))
        assertTrue(window.contains("cancelRecovery(id)"))
    }

    @Test
    fun reinviteSenderMarksSentReinviteWithoutRefusing() {
        val idx = engine.indexOf("override fun reinviteActiveRelayCalls(relayKey: String)")
        assertTrue("missing reinviteActiveRelayCalls", idx >= 0)
        val window = engine.substring(idx, idx + 1700)
        assertTrue(window.contains("val rc = call.update(params)"))
        assertTrue(window.contains("if (rc == 0)"))
        assertTrue(window.contains("markOurCallUpdate(key)"))
        // RANK2 sender refuse-half dropped per verdict section 5 conditional
        // ((a)-(c) cover the target): the sender must not refuse the send.
        assertFalse(window.contains("ourCallUpdateUnanswered(key)"))
    }

    @Test
    fun holdSenderSendsPauseUnrefused() {
        val idx = engine.indexOf("override fun setHold(key: String, hold: Boolean): Boolean {")
        assertTrue("missing setHold", idx >= 0)
        val window = engine.substring(idx, idx + 900)
        assertTrue(window.contains("call.pause()"))
        assertFalse("sender refuse-half dropped", window.contains("ourCallUpdateUnanswered(key)"))
    }

    @Test
    fun videoToggleSenderMarksSentUpdateWithoutRefusing() {
        assertFalse(engine.contains("ourCallUpdateUnanswered(key)"))
        assertTrue(engine.contains("markOurCallUpdate(key)"))
    }

    @Test
    fun settledCallbackConcludesMarkedTransaction() {
        val idx = engine.indexOf("private fun handleCallState(")
        assertTrue("missing handleCallState", idx >= 0)
        val window = engine.substring(idx, idx + 900)
        assertTrue(window.contains("settleOurCallUpdate(settlingKey)"))
    }

    @Test
    fun guardAutoReleasesPastSipTimerF() {
        assertTrue(engine.contains("CALL_UPDATE_OPEN_CAP_MS"))
        assertTrue(engine.contains("now - at > CALL_UPDATE_OPEN_CAP_MS"))
    }

    @Test
    fun drainRebuildsOneAccountInPlaceWithoutPurgingOthers() {
        val idx = engine.indexOf("private fun drainPendingRebuilds()")
        assertTrue("missing drainPendingRebuilds", idx >= 0)
        val end = engine.indexOf("private fun rebuildDeferredAccount(")
        val window = engine.substring(idx, if (end > idx) end else idx + 2000)
        assertTrue(window.contains("rebuildDeferredAccount(acc)"))
        assertFalse(window.contains("syncAccounts(listOf(acc))"))
        // the single-account rebuild must run with the purge suppressed
        val syncIdx = engine.indexOf("override fun syncAccounts(list: List<SipAccount>)")
        assertTrue("missing syncAccounts", syncIdx >= 0)
        val syncWindow = engine.substring(syncIdx, syncIdx + 1200)
        assertTrue(syncWindow.contains("if (!rebuildingDeferred)"))
        val guardAt = syncWindow.indexOf("if (!rebuildingDeferred) {")
        val purgeAt = syncWindow.indexOf("(accounts.keys - wanted.keys)", guardAt)
        assertTrue("purge must sit behind the drain guard", purgeAt > guardAt && guardAt >= 0)
    }
}
