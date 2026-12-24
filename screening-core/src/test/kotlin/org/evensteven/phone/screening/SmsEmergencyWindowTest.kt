package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F2 texts emergency-callback protection (ES-SMS23): within the 48h window
 * after an emergency call a text from an unsaved listed number
 * (dispatcher/clinic) must NOT be blocked or warned when that list is set to
 * move texts/warn. Both SIP and SIM texts inside the window survive; outside
 * (48h01) the list rule applies again. The recently-dialled exemption rings
 * the same way, with explicit deny still winning above it.
 */
class SmsEmergencyWindowTest {

    private val enabled = SmsScreeningConfig(enabled = true)

    private fun sms(
        sender: String = "+12045550199",
        afterEmergencyCall: Boolean = false,
        recentlyDialled: Boolean = false,
    ) = IncomingSms(
        sender = sender,
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        body = "",
        afterEmergencyCall = afterEmergencyCall,
        recentlyDialled = recentlyDialled,
    )

    private fun decide(
        sender: String = "+12045550199",
        config: SmsScreeningConfig = enabled,
        action: TextsListAction? = null,
        afterEmergencyCall: Boolean = false,
        recentlyDialled: Boolean = false,
    ): ScreeningDecision =
        ScreeningRules.decideSms(sms(sender, afterEmergencyCall, recentlyDialled), config, action)

    /** True while [EmergencyCallbackWindow] is open, 47h59 after the emergency call. */
    private fun windowFlag(at47h59: Boolean): Boolean =
        EmergencyCallbackWindow.isOpen(1_000L, 1_000L + if (at47h59) 47L * 60 * 60 * 1000 + 59L * 60 * 1000 else 48L * 60 * 60 * 1000 + 60L * 1000)

    // ---------- inside the window: never blocked or warned ----------

    @Test
    fun simTextInsideWindow_listMove_notBlocked() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(action = TextsListAction.MoveToBlocked, afterEmergencyCall = windowFlag(true)),
        )
    }

    @Test
    fun simTextInsideWindow_listWarn_notWarned() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(action = TextsListAction.Warn, afterEmergencyCall = windowFlag(true)),
        )
    }

    @Test
    fun sipTextInsideWindow_listMove_notBlocked() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "5551234567", action = TextsListAction.MoveToBlocked, afterEmergencyCall = windowFlag(true)),
        )
    }

    @Test
    fun sipTextInsideWindow_listWarn_notWarned() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "5551234567", action = TextsListAction.Warn, afterEmergencyCall = windowFlag(true)),
        )
    }

    @Test
    fun insideWindow_evenExplicitDenyRings_mirrorsCalls() {
        val cfg = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(config = cfg, action = TextsListAction.MoveToBlocked, afterEmergencyCall = windowFlag(true)),
        )
    }

    @Test
    fun insideWindow_screeningOffStillRings() {
        val cfg = enabled.copy(enabled = false)
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(config = cfg, action = TextsListAction.MoveToBlocked, afterEmergencyCall = windowFlag(true)),
        )
    }

    // ---------- outside the window: the list rule applies again ----------

    @Test
    fun simTextOutsideWindow48h01_listMove_blockedAgain() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(action = TextsListAction.MoveToBlocked, afterEmergencyCall = windowFlag(false)),
        )
    }

    @Test
    fun simTextOutsideWindow48h01_listWarn_warnedAgain() {
        assertEquals(
            ScreeningDecision.AllowWarn(),
            decide(action = TextsListAction.Warn, afterEmergencyCall = windowFlag(false)),
        )
    }

    @Test
    fun sipTextOutsideWindow48h01_listMove_blockedAgain() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(sender = "5551234567", action = TextsListAction.MoveToBlocked, afterEmergencyCall = windowFlag(false)),
        )
    }

    @Test
    fun outsideWindow_withoutFlag_unchanged() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(action = TextsListAction.MoveToBlocked),
        )
    }

    // ---------- coordinator level: outcome inside window ----------

    private class FakeSnapshots : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
            takenAtMs = nowMs,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = true,
            ownComponentEligible = true,
            screeningPermissionGranted = true,
            smsRoleHeld = true,
        )
    }

    private fun coordinator() = SmsScreeningCoordinator(FakeSnapshots(), { enabled }, { 0L }, budgetMs = 500)

    @Test
    fun coordinator_simTextInsideWindow_move_delivers() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator().onIncomingSms(sms(afterEmergencyCall = windowFlag(true)), TextsListAction.MoveToBlocked),
        )
    }

    @Test
    fun coordinator_sipTextInsideWindow_warn_deliversUnwarned() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator().onIncomingSms(
                sms("5551234567", afterEmergencyCall = windowFlag(true)),
                TextsListAction.Warn,
            ),
        )
    }

    @Test
    fun coordinator_outsideWindow_warn_stillWarns() {
        assertEquals(
            ScreeningOutcome.AllowWithWarn(),
            coordinator().onIncomingSms(sms(), TextsListAction.Warn),
        )
    }

    // ---------- recently-dialled exemption ----------

    @Test
    fun recentlyDialled_listMove_notBlocked() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(action = TextsListAction.MoveToBlocked, recentlyDialled = true),
        )
    }

    @Test
    fun recentlyDialled_listWarn_notWarned() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(action = TextsListAction.Warn, recentlyDialled = true),
        )
    }

    @Test
    fun recentlyDialled_sipSender_notBlocked() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide(sender = "5551234567", action = TextsListAction.MoveToBlocked, recentlyDialled = true),
        )
    }

    @Test
    fun recentlyDialled_stillLosesToExplicitDeny_mirrorsCalls() {
        val cfg = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            decide(config = cfg, action = TextsListAction.MoveToBlocked, recentlyDialled = true),
        )
    }

    @Test
    fun notRecentlyDialled_listMove_blocked() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SPAM_LIST),
            decide(action = TextsListAction.MoveToBlocked),
        )
    }
}
