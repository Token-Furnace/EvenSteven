package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Refs #1314 fix (1)-(4) source pins, in order: SDK repair switched off before
 * core starts; app sends the ONE repair update itself behind the settle window;
 * one repair per change, never under an open INVITE transaction, emergency never
 * delayed; every active call repaired (held ones, two calls) keeping encryption
 * and hold. RED on clean main where none of the seams exist.
 */
class Linphone1314RepairSenderTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    // ---------------------------------------------------------------- (1)

    @Test
    fun sdkRepairBrokenCallsSwitchedOffBeforeCoreStarts() {
        val setAt = engine.indexOf("core.config.setInt(\"sip\", \"repair_broken_calls\", 0)")
        assertTrue("missing sip repair_broken_calls=0", setAt >= 0)
        val startAt = engine.indexOf("core.start()", setAt)
        assertTrue("missing core.start() after config", startAt >= 0)
        assertTrue("config must be set BEFORE core starts", startAt > setAt)
        // the SDK gate is documented with its source lines (repairIfBroken gate)
        val docAt = engine.indexOf("repair_broken_calls\",1)")
        assertTrue("SDK gate default documented", docAt >= 0)
    }

    @Test
    fun sdkRepairOffDocumentationNamesTheGatedReinviteAndWhatElseStops() {
        val setAt = engine.indexOf("core.config.setInt(\"sip\", \"repair_broken_calls\", 0)")
        assertTrue(setAt >= 0)
        val window = engine.substring(Math.max(0, setAt - 2600), setAt)
        assertTrue(window.contains("reinviteToRecoverFromConnectionLoss"))
        assertTrue(window.contains("StreamsRunning/Paused/PausedByRemote"))
        assertTrue(window.contains("refreshContactAddress"))
        assertTrue(window.contains("cancelInvite"))
    }

    // ---------------------------------------------------------------- (2)

    @Test
    fun settleWindowCountedFromNetworkChangeNotFromOk() {
        val armAt = engine.indexOf("private fun noteDefaultNetworkChange()")
        assertTrue("missing noteDefaultNetworkChange", armAt >= 0)
        val armWindow = engine.substring(armAt, armAt + 400)
        assertTrue(armWindow.contains("repairChangeMs = SystemClock.elapsedRealtime()"))
        val checkAt = engine.indexOf("private fun checkRepair()")
        assertTrue("missing checkRepair", checkAt >= 0)
        val checkWindow = engine.substring(checkAt, checkAt + 1600)
        assertTrue(checkWindow.contains("REPAIR_SETTLE_MS"))
        assertTrue(checkWindow.contains("now - repairChangeMs < REPAIR_SETTLE_MS"))
        assertTrue(checkWindow.contains("repairChangeMs + REPAIR_SETTLE_MS - now"))
        assertTrue(engine.contains("private const val REPAIR_SETTLE_MS = 1000L"))
    }

    @Test
    fun okBeforeWindowWaitsForRestAndRechecksRegisteredCallThereNoUpdateRunning() {
        val checkAt = engine.indexOf("private fun checkRepair()")
        assertTrue(checkAt >= 0)
        val window = engine.substring(checkAt, checkAt + 3000)
        assertTrue(window.contains("accountRegisteredForCall(it)"))
        assertTrue(window.contains("repairTransactionOpen()"))
        assertTrue(window.contains("waiting"))
    }

    @Test
    fun newNetworkChangeRestartsWaitAndRearms() {
        val armAt = engine.indexOf("private fun noteDefaultNetworkChange()")
        assertTrue(armAt >= 0)
        val window = engine.substring(armAt, armAt + 500)
        assertTrue(window.contains("repairSentKeys.clear()"))
        assertTrue(window.contains("removeCallbacks(repairCheck)"))
    }

    @Test
    fun registeredGateRequiresAccountOk() {
        val idx = engine.indexOf("private fun accountRegisteredForCall(key: String): Boolean {")
        assertTrue("missing accountRegisteredForCall", idx >= 0)
        val window = engine.substring(idx, idx + 400)
        assertTrue(window.contains("LinRegState.Ok"))
    }

    // ---------------------------------------------------------------- (3)

    @Test
    fun oneRepairPerChange() {
        val idx = engine.indexOf("private fun sendRepairUpdates(keys: List<String>)")
        assertTrue("missing sendRepairUpdates", idx >= 0)
        val window = engine.substring(idx, idx + 1200)
        assertTrue(window.contains("call.update(params)"))
        assertTrue(engine.contains("repairSentKeys.addAll(sendRepairUpdates(ready))"))
        assertTrue(engine.contains("private val repairSentKeys"))
    }

    @Test
    fun neverWhileInviteTransactionOpenSetupStatesIncluded() {
        assertTrue(engine.contains("SETUP_TRANSACTION_OPEN_STATES"))
        val idx = engine.indexOf("private fun repairTransactionOpen(): Boolean {")
        assertTrue("missing repairTransactionOpen", idx >= 0)
        val window = engine.substring(idx, idx + 500)
        assertTrue(window.contains("callUpdateOpen()"))
        assertTrue(window.contains("SETUP_TRANSACTION_OPEN_STATES"))
        val statesIdx = engine.indexOf("private val SETUP_TRANSACTION_OPEN_STATES = setOf(")
        assertTrue(statesIdx >= 0)
        val states = engine.substring(statesIdx, statesIdx + 400)
        assertTrue(states.contains("OutgoingInit"))
        assertTrue(states.contains("IncomingReceived"))
    }

    @Test
    fun missedPassRetriedAfterTransactionEnds() {
        val checkAt = engine.indexOf("} else if (ready.isNotEmpty()) {")
        assertTrue(checkAt >= 0)
        val window = engine.substring(checkAt, checkAt + 700)
        assertTrue(window.contains("postDelayed(repairCheck"))
        val settleAt = engine.indexOf("mainHandler.post { checkRepair() }")
        assertTrue("handleCallState must re-post the check", settleAt >= 0)
    }

    @Test
    fun emergencyCallsNeverDelayed() {
        assertTrue(engine.contains("emergencyByKey.add(key)"))
        assertTrue(engine.contains("if (emergencyDialing) emergencyByKey.add(key)"))
        val checkAt = engine.indexOf("val emergency = eligible.any { it in emergencyByKey }")
        assertTrue("emergency exempt from settle window", checkAt >= 0)
        val window = engine.substring(checkAt, checkAt + 400)
        assertTrue(window.contains("!emergency && now - repairChangeMs < REPAIR_SETTLE_MS"))
        assertTrue(engine.contains("EMERGENCY_RETRY_MS"))
    }

    // ---------------------------------------------------------------- (4)

    @Test
    fun everyActiveCallRepairedHeldOnesAndTwoCalls() {
        val idx = engine.indexOf("private val REPAIRABLE_CALL_STATES = setOf(")
        assertTrue("missing REPAIRABLE_CALL_STATES", idx >= 0)
        val states = engine.substring(idx, idx + 200)
        assertTrue(states.contains("StreamsRunning"))
        assertTrue(states.contains("Paused"))
        assertTrue(states.contains("PausedByRemote"))
        val sendIdx = engine.indexOf("private fun sendRepairUpdates(keys: List<String>)")
        assertTrue(sendIdx >= 0)
        val window = engine.substring(sendIdx, sendIdx + 1200)
        assertTrue(window.contains("keys.forEach"))
    }

    @Test
    fun updateKeepsEncryptionAndHoldState() {
        val idx = engine.indexOf("private fun sendRepairUpdates(keys: List<String>)")
        assertTrue(idx >= 0)
        val window = engine.substring(idx, idx + 1200)
        assertTrue(window.contains("requiredByKey[key]?.let { params.mediaEncryption"))
        assertTrue(window.contains("forceStreamsDirAccordingToState"))
        assertTrue(window.contains("markOurCallUpdate(key)"))
    }

    @Test
    fun reallyBrokenLinesDisarmRepairSender() {
        val checkAt = engine.indexOf("private fun checkRepair()")
        assertTrue(checkAt >= 0)
        val window = engine.substring(checkAt, checkAt + 4000)
        assertTrue(window.contains("reallyBrokenStates"))
    }
}
