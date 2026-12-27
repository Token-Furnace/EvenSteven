package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1314 last-push guard family: the three fix-shape guards (Refused-branch
 * mid-call removal after the call, orphan purge while a call is live, relay
 * rebound re-INVITE/refresh gated while a call update is open or setup). RED on
 * clean main where every guard seam below is absent.
 */
class Linphone1314LastPushGuardsTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun refusedBranchPostponesAccountRemovalUntilCallEnded() {
        val idx = engine.indexOf("is LinphoneAccountGate.Refused ->")
        assertTrue("missing Refused branch", idx >= 0)
        val window = engine.substring(idx, idx + 2000)
        // guard (a): with a call running the Refused removeAccount goes AFTER
        // the call - postponed (pendingRemovals), refusal published now
        assertTrue(window.contains("churnDeferredWhileCallRunning("))
        assertTrue(window.contains("pendingRemovals.add(acc.id)"))
        assertTrue(window.contains("listener.onRegistrationChanged("))
        val guardAt = window.indexOf("pendingRemovals.add(acc.id)")
        val removeAt = window.indexOf("removeAccount(acc.id)", guardAt)
        assertTrue("postponed removal must precede the immediate teardown", removeAt > guardAt && guardAt >= 0)
        // really broken lines still tear down mid-call (recovery owed)
        assertTrue(window.contains("registrationReallyBroken(acc.id)"))
    }

    @Test
    fun refusedBranchPublishesRefusalWhileDeferring() {
        val idx = engine.indexOf("is LinphoneAccountGate.Refused ->")
        assertTrue("missing Refused branch", idx >= 0)
        val window = engine.substring(idx, idx + 1200)
        val deferAt = window.indexOf("pendingRemovals.add(acc.id)")
        assertTrue("defer branch must publish the refusal verdict now", deferAt >= 0)
        val publishAt = window.indexOf("onRegistrationChanged", deferAt)
        assertTrue("refusal publishes at defer time", publishAt > deferAt)
    }

    @Test
    fun orphanPurgeSparesLiveCallLinesUntilCallEnded() {
        val purgeIdx = engine.indexOf("val orphaned = (accounts.keys - wanted.keys)")
        assertTrue("missing orphan purge", purgeIdx >= 0)
        val window = engine.substring(purgeIdx, purgeIdx + 900)
        // guard (b): live-call lines survive the purge - postponed until the
        // call ended; other orphans keep the teardown
        assertTrue(window.contains("lineHasLiveCall(it)"))
        assertTrue(window.contains("pendingRemovals.add(id)"))
        val postponedAt = window.indexOf("pendingRemovals.add(id)")
        val purgeAt = window.indexOf("removeAccount(it)", postponedAt)
        assertTrue("postponed orphans before the immediate purge", purgeAt > postponedAt && postponedAt >= 0)
        assertTrue(window.contains("orphaned - orphanedLive"))
    }

    @Test
    fun postponedRemovalsDrainOnlyAfterTheirCallsEnded() {
        val idx = engine.indexOf("private fun drainRemovals()")
        assertTrue("missing drainRemovals", idx >= 0)
        val window = engine.substring(idx, idx + 800)
        assertTrue(window.contains("lineHasLiveCall(it)"))
        assertTrue(window.contains("removeAccount(id)"))
        val liveAt = window.indexOf("lineHasLiveCall(it)")
        val removeAt = window.indexOf("removeAccount(id)", liveAt)
        assertTrue("live-call lines keep their account", removeAt > liveAt)
    }

    @Test
    fun keepaliveTickDrainsPostponedRemovalsWithoutTerminalCallback() {
        val idx = engine.indexOf("private fun keepaliveTick()")
        assertTrue("missing keepaliveTick", idx >= 0)
        val window = engine.substring(idx, idx + 1600)
        // Post-call cleanup must not depend on the terminal callback arriving:
        // the periodic heartbeat applies a postponed removal/rebuild once its
        // call ended, and keeps a line that still has a live call.
        val pendingAt = window.indexOf("pendingRemovals.isNotEmpty() || pendingRebuilds.isNotEmpty()")
        assertTrue("heartbeat must be gated on pending work", pendingAt >= 0)
        val drainAt = window.indexOf("drainRemovals()", pendingAt)
        assertTrue("heartbeat must drain postponed removals", drainAt > pendingAt)
        val rebuildAt = window.indexOf("drainPendingRebuilds()", pendingAt)
        assertTrue("heartbeat must drain postponed rebuilds", rebuildAt > pendingAt && rebuildAt < drainAt)
        assertTrue("drain must run on the main handler (no re-entrant SDK callback)",
            window.indexOf("mainHandler.post", pendingAt) in pendingAt until drainAt)
    }

    @Test
    fun reconciledEndDrainsPostponedRemovals() {
        val idx = engine.indexOf("override fun reconcileEnd(key: String)")
        assertTrue("missing reconcileEnd", idx >= 0)
        val window = engine.substring(idx, idx + 2200)
        val finishAt = window.indexOf("finishCall(key, \"Call ended\")")
        assertTrue("reconcileEnd must finish the call", finishAt >= 0)
        val drainAt = window.indexOf("drainRemovals()", finishAt)
        assertTrue("reconciled end must drain postponed removals",
            drainAt > finishAt && drainAt >= 0)
        assertTrue("drain must be gated on pending work",
            window.indexOf("pendingRemovals.isNotEmpty()", finishAt) in finishAt until drainAt)
    }

    @Test
    fun reenteredSyncAccountsCancelsPostponementForReaddedLine() {
        val idx = engine.indexOf("override fun syncAccounts(list: List<SipAccount>)")
        assertTrue("missing syncAccounts", idx >= 0)
        val window = engine.substring(idx, idx + 900)
        assertTrue(window.contains("pendingRemovals.removeAll(wanted.keys)"))
    }

    @Test
    fun relayReboundReinviteGatedWhileUpdateOpenOrSetup() {
        val idx = engine.indexOf("override fun reinviteActiveRelayCalls(relayKey: String)")
        assertTrue("missing reinviteActiveRelayCalls", idx >= 0)
        val window = engine.substring(idx, idx + 1700)
        // guard (c): the re-INVITE sweep must not fire while a call update is
        // open or a call is in setup; really broken lines still recover
        assertTrue(window.contains("relayReboundGate()"))
        val gateAt = window.indexOf("relayReboundGate()")
        val sendAt = window.indexOf("call.update(params)", gateAt)
        assertTrue("gate precedes the re-INVITE send", sendAt > gateAt && gateAt >= 0)
        assertTrue(window.contains("deferred while call update open / setup"))
    }

    @Test
    fun relayReboundGateAsksSetupStatesAndReallyBrokenLines() {
        val idx = engine.indexOf("private fun relayReboundGate()")
        assertTrue("missing relayReboundGate", idx >= 0)
        val window = engine.substring(idx, idx + 1200)
        assertTrue(window.contains("CALL_SETUP_STATES"))
        assertTrue(window.contains("callUpdateOpen()"))
        assertTrue(window.contains("registrationReallyBroken(it)"))
        assertTrue(window.contains("accountIdOfCallKey(key)"))
    }

    @Test
    fun setupStatesCoverPreConfirmedDialogs() {
        val idx = engine.indexOf("CALL_SETUP_STATES")
        assertTrue("missing CALL_SETUP_STATES", idx >= 0)
        val window = engine.substring(idx, idx + 500)
        assertTrue(window.contains("Call.State.IncomingReceived"))
        assertTrue(window.contains("Call.State.OutgoingRinging"))
        assertTrue(window.contains("Call.State.IncomingEarlyMedia"))
    }

    @Test
    fun reallyBrokenRefusedLineStillTearsDownMidCall() {
        val idx = engine.indexOf("is LinphoneAccountGate.Refused ->")
        assertTrue("missing Refused branch", idx >= 0)
        val window = engine.substring(idx, idx + 2000)
        // the defer decision carries the really-broken exception: Failed lines
        // tear down mid-call (recovery owed), Cleared postpones like healthy
        assertTrue(window.contains("registrationReallyBroken(acc.id)"))
        assertFalse("really broken defers nothing", churnDeferredWhileCallRunning(true, true, true))
        assertTrue("healthy line under a live call defers", churnDeferredWhileCallRunning(true, true, false))
    }
}
