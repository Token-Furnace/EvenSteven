package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Refs #1314 seat-review MEDIUM (5): really-broken disarm parks the sender with a
 * one-shot re-arm debt; the line's registration Ok re-arms it exactly once so
 * Failed->Ok recovery without a network transition still sends the owed repair
 * pass. One-per-change epoch preserved (repairChangeMs / repairSentKeys
 * untouched by the re-arm, no key clear on the really-broken disarm);
 * emergency stamp exempt path untouched. RED on the fix tree without fix (5).
 */
class Linphone1314RearmAfterFailedTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun reallyBrokenDisarmParksOneShotRearmDebt() {
        assertTrue(engine.contains("private var disarmedByRecovery = false"))
        val disarmAt = engine.indexOf("waitingStuck.size == waiting.size")
        assertTrue("missing really-broken disarm", disarmAt >= 0)
        val unsentAt = engine.indexOf("val unsentReady", disarmAt)
        assertTrue("missing unsentReady after disarm", unsentAt > disarmAt)
        val window = engine.substring(disarmAt, unsentAt)
        assertTrue(window.contains("disarmedByRecovery = true"))
        assertTrue(window.contains("repairArmed = false"))
        // epoch bookkeeping preserved on the recovery disarm: keys keep the
        // already-sent calls of this change so the re-armed pass never re-sends.
        assertFalse(window.contains("repairSentKeys.clear()"))
    }

    @Test
    fun registrationOkRearmsParkedSenderOneShot() {
        val cbAt = engine.indexOf("override fun onAccountRegistrationStateChanged")
        assertTrue("missing registration callback", cbAt >= 0)
        val netAt = engine.indexOf("override fun onNetworkReachable", cbAt)
        assertTrue("missing onNetworkReachable after callback", netAt > cbAt)
        val window = engine.substring(cbAt, netAt)
        assertTrue(window.contains("!repairArmed && disarmedByRecovery"))
        assertTrue(window.contains("LinRegState.Ok"))
        assertTrue(window.contains("mainHandler.post { checkRepair() }"))
        // one-shot: the debt is consumed before the re-arm, never re-fired by a
        // later Ok refresh while armed or parked-for-other-reasons.
        val debtAt = window.indexOf("disarmedByRecovery = false")
        val armAt = window.indexOf("repairArmed = true")
        assertTrue("one-shot consume missing", debtAt >= 0 && armAt > debtAt)
        assertFalse(window.contains("repairChangeMs ="))
        assertFalse(window.contains("repairSentKeys.clear()"))
    }

    @Test
    fun newNetworkChangeClearsParkedDebt() {
        val armAt = engine.indexOf("private fun noteDefaultNetworkChange()")
        assertTrue("missing noteDefaultNetworkChange", armAt >= 0)
        val window = engine.substring(armAt, armAt + 400)
        assertTrue(window.contains("repairArmed = true"))
        assertTrue(window.contains("disarmedByRecovery = false"))
        assertTrue(window.contains("repairSentKeys.clear()"))
    }

    @Test
    fun parkedDebtOnlyFromReallyBrokenDisarm() {
        // the other disarms (no eligible call / all sent) park no debt: an Ok
        // refresh there must not re-arm a spent epoch.
        val checkAt = engine.indexOf("private fun checkRepair()")
        assertTrue(checkAt >= 0)
        val eligibleWindow = engine.substring(checkAt, checkAt + 1200)
        assertTrue(eligibleWindow.contains("if (eligible.isEmpty()) {"))
        val emptyDisarm = engine.substring(
            engine.indexOf("if (eligible.isEmpty()) {", checkAt),
            engine.indexOf("val emergency", checkAt)
        )
        assertFalse(emptyDisarm.contains("disarmedByRecovery"))
        val sentDisarm = engine.substring(
            engine.indexOf("val unsentReady", checkAt),
            engine.indexOf("mainHandler.removeCallbacks(repairCheck)", engine.indexOf("val unsentReady", checkAt))
        )
        assertFalse(sentDisarm.contains("disarmedByRecovery"))
    }
}
