package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Refs #1314 source pins: no reconnect of a freshly registered line while an
 * in-dialog call update (re-INVITE) is unanswered; really broken lines still
 * recover. RED on clean main where the teardown runs unconditionally.
 */
class Linphone1314ReconnectGuardTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun syncAccountsAdmittedBranchDefersRebuildWhileCallRunning() {
        val idx = engine.indexOf("is LinphoneAccountGate.Admitted ->")
        assertTrue("missing Admitted branch", idx >= 0)
        val window = engine.substring(idx, idx + 4200)
        assertTrue(window.contains("lineHasLiveCall(acc.id)"))
        assertTrue(window.contains("!registrationReallyBroken(acc.id)") || window.contains("registrationReallyBroken(acc.id)"))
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
