package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Wiring contract for SIM texts spam-list filtering (#958 PR2).
 *
 * Pins the behaviour the delivery runtime relies on: the texts-list action
 * resolved from matching lists is threaded into
 * [SmsScreeningCoordinator.onIncomingSms] and the coordinator's outcome is
 * trusted (AllowWithWarn delivers; no list block is reapplied after it).
 *
 * These are pure (JVM) tests: they exercise [ScreeningRules.decideSms] and
 * the coordinator directly, mirroring the existing SmsListMatchTest /
 * SmsEmergencyWindowTest style, so they run without Android APIs.
 */
class SmsTextsWiringTest {

    private val enabled = SmsScreeningConfig(enabled = true)

    private class AllowedSnapshots : RoleSnapshotSource {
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

    private class NoSmsRoleSnapshots : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
            takenAtMs = nowMs,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = true,
            ownComponentEligible = true,
            screeningPermissionGranted = true,
            smsRoleHeld = false,
        )
    }

    private fun coordinator(snapshots: RoleSnapshotSource = AllowedSnapshots()) =
        SmsScreeningCoordinator(snapshots, { enabled }, { 0L }, budgetMs = 500)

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

    // listed sender + MOVE_TO_BLOCKED -> blocked (Reject SPAM_LIST)
    @Test
    fun listedSender_moveToBlocked_rejectsToBlocked() {
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.SPAM_LIST),
            coordinator().onIncomingSms(sms(), TextsListAction.MoveToBlocked),
        )
    }

    // listed + WARN -> AllowWithWarn (delivers, one warning notice app-side)
    @Test
    fun listedSender_warn_allowsWithWarn() {
        assertEquals(
            ScreeningOutcome.AllowWithWarn(),
            coordinator().onIncomingSms(sms(), TextsListAction.Warn),
        )
    }

    // OFF / null action -> Allow (legacy no-list behaviour)
    @Test
    fun offAction_allows() {
        assertEquals(ScreeningOutcome.Allow, coordinator().onIncomingSms(sms()))
        assertEquals(ScreeningOutcome.Allow, coordinator().onIncomingSms(sms(), null))
    }

    // afterEmergencyCall -> Allow even if the listed sender is set to block
    @Test
    fun afterEmergencyCall_allowsEvenListedBlock() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator().onIncomingSms(
                sms(afterEmergencyCall = true), TextsListAction.MoveToBlocked,
            ),
        )
    }

    // recentlyDialled -> Allow despite the list block
    @Test
    fun recentlyDialled_allows() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator().onIncomingSms(
                sms(recentlyDialled = true), TextsListAction.MoveToBlocked,
            ),
        )
    }

    // SMS role lost -> fail open: NoResponse (delivery path allows)
    @Test
    fun smsRoleLost_failOpen() {
        assertEquals(
            ScreeningOutcome.NoResponse,
            coordinator(NoSmsRoleSnapshots()).onIncomingSms(sms(), TextsListAction.MoveToBlocked),
        )
    }

    // #448 SMS screening off must not hide a user-set texts list block
    @Test
    fun screeningOff_listedBlockStillApplies() {
        val off = SmsScreeningCoordinator(AllowedSnapshots(), { SmsScreeningConfig(enabled = false) }, { 0L }, budgetMs = 500)
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.SPAM_LIST),
            off.onIncomingSms(sms(), TextsListAction.MoveToBlocked),
        )
        assertEquals(ScreeningOutcome.Allow, off.onIncomingSms(sms(), null))
        assertEquals(
            ScreeningOutcome.Allow,
            off.onIncomingSms(
                IncomingSms(
                    sender = "+12045550199",
                    identity = CallerIdentity.Saved("Pat"),
                ),
                TextsListAction.MoveToBlocked,
            ),
        )
    }
}
