package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1330 item5 held-without-debt guard (sip-net retest LEG1 HELD leg): a held
 * call whose line went offline (dead registration publish) without an
 * app-side end owes its hang-up first - the deferred-end debt is recorded
 * without any local teardown while offline, the owed BYE flushes on
 * re-registration via retryPendingByes, and the #1330 marker (owesHangup
 * true) keeps the repair sender off the call meanwhile (checkRepair filter).
 * RED on the pre-fix head where the sweep does not exist.
 */
class HeldOfflineOwed1330GuardTest {

    private fun coordinator(): String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    @Test
    fun heldOfflineSweepRecordsDebtAndMarkerWithoutTeardown() {
        val at = coordinator().indexOf("private fun oweHeldCallsWithoutAppSideEnd(accountId: String)")
        assertTrue("held-without-debt sweep missing", at >= 0)
        val window = coordinator().substring(at, at + 2400)
        assertTrue("sweep must cover held legs", window.contains("CallPhase.ON_HOLD"))
        assertTrue("sweep must cover isOnHold legs", window.contains("it.isOnHold"))
        assertTrue("sweep must skip already-ended legs", window.contains("CallPhase.ENDED"))
        assertTrue(
            "sweep must record the deferred-end debt (owed BYE)",
            window.contains("pendingByes.record(info.callId, line.accountId, nowMs)")
        )
        assertTrue(
            "sweep must push the #1330 marker true (repair sender skips owed calls)",
            window.contains("eng.noteOwedHangup(info.callId, true)")
        )
        assertTrue(
            "sweep must log the owed-hang-up-first verdict",
            window.contains("sip_bye_owed_held_offline")
        )
        assertTrue(
            "sweep must skip a dialog already gone app-side",
            window.contains("eng.hasCall(info.callId)")
        )
    }

    @Test
    fun deadRegistrationPublishTriggersTheSweepOncePerEpisode() {
        val at = coordinator().indexOf("override fun onRegistrationChanged(status: AccountStatus)")
        assertTrue("onRegistrationChanged override missing", at >= 0)
        val window = coordinator().substring(at, at + 4200)
        assertTrue(
            "dead publish must trigger the sweep",
            window.contains("oweHeldCallsWithoutAppSideEnd(status.accountId)")
        )
        assertTrue(
            "dead states UNREGISTERED/ERROR",
            window.contains("RegistrationState.UNREGISTERED || status.state == RegistrationState.ERROR")
        )
        assertTrue(
            "sweep must run once per dead episode",
            window.contains("heldOfflineOwedMarked.add(status.accountId)")
        )
        assertTrue(
            "REGISTERED publish clears the episode latch",
            window.contains("heldOfflineOwedMarked.remove(status.accountId)")
        )
    }
}
