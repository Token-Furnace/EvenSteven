package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for screening decisions.
 */
class ScreeningRegressionTest {

    private class FakeSnapshots(
        var sdk: Int = 35,
        var available: Boolean = true,
        var held: Boolean = true,
        var ownEligible: Boolean = true,
        var stale: Boolean = false,
        val queued: ArrayDeque<RoleSnapshot> = ArrayDeque(),
    ) : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot {
            queued.removeFirstOrNull()?.let { return it }
            return RoleSnapshot(
                takenAtMs = if (stale) nowMs - 10_000 else nowMs,
                sdkInt = sdk, roleAvailable = available, roleHeld = held,
                ownComponentEligible = ownEligible
            )
        }
    }

    private val enabled = ScreeningConfig(enabled = true)
    private fun call(
        number: String? = "+12045550199",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number, presentation, identity)

    private fun coordinator(
        snapshots: FakeSnapshots = FakeSnapshots(),
        config: ScreeningConfig = enabled,
        clock: () -> Long = { 0L },
        budget: Long = 500,
    ) = ScreeningCoordinator(snapshots, { config }, clock, budgetMs = budget)

    // ---------- 1. policy changes ----------
    @Test
    fun policy_changes_change_outcome_deterministically() {
        val cases = listOf(
            enabled to ScreeningOutcome.Allow,
            enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)) to ScreeningOutcome.Reject(RejectReason.UNKNOWN),
            enabled.copy(explicitDeny = setOf("+12045550199")) to ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            enabled.copy(enabled = false, actions = rejecting(CallRule.NOT_CONTACT)) to ScreeningOutcome.Allow,
        )
        for ((cfg, expected) in cases) {
            repeat(3) {
                assertEquals("config=$cfg", expected, coordinator(config = cfg).onIncomingCall(call()))
            }
        }
    }

    @Test
    fun policy_change_is_not_cached_between_evaluations() {
        assertEquals(ScreeningOutcome.Allow, coordinator(config = enabled).onIncomingCall(call()))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.UNKNOWN),
            coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT))).onIncomingCall(call())
        )
        // switching back must allow again (no sticky policy state)
        assertEquals(ScreeningOutcome.Allow, coordinator(config = enabled).onIncomingCall(call()))
    }

    // ---------- 2. stale / replaced account during timeout ----------
    @Test
    fun stale_snapshot_at_recheck_during_timeout_fails_open() {
        val queued = ArrayDeque<RoleSnapshot>()
        queued.add(RoleSnapshot(0, 35, true, true, true))                 // start: fresh, eligible
        queued.add(RoleSnapshot(0, 35, true, true, true))                 // recheck: STALE (taken at 0, now 6000 > TTL 5000)
        val times = ArrayDeque(listOf(0L, 6000L, 6000L))
        val out = coordinator(
            FakeSnapshots(queued = queued),
            enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)),
            clock = { times.removeFirst() },
            budget = 10_000
        ).onIncomingCall(call())
        assertEquals("stale authorization at the recheck must fail open", ScreeningOutcome.Allow, out)
    }

    @Test
    fun replaced_account_during_timeout_never_rejects() {
        val queued = ArrayDeque<RoleSnapshot>()
        queued.add(RoleSnapshot(0, 35, true, true, true))                 // start: eligible
        queued.add(RoleSnapshot(6000, 35, true, true, false))             // account replaced by another app
        val times = ArrayDeque(listOf(0L, 6000L, 6000L))
        val out = coordinator(
            FakeSnapshots(queued = queued),
            enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)),
            clock = { times.removeFirst() },
            budget = 10_000
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
        assertFalse(out is ScreeningOutcome.Reject || out is ScreeningOutcome.SilentReject)
    }

    @Test
    fun timeout_equality_with_live_account_allows() {
        val times = ArrayDeque(listOf(0L, 100L, 100L))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(FakeSnapshots(), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)), clock = { times.removeFirst() }, budget = 100)
                .onIncomingCall(call())
        )
    }

    // ---------- 3. locked / unknown contacts ----------
    @Test
    fun locked_contacts_identity_fails_open() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
                .onIncomingCall(call(identity = CallerIdentity.ContactsUnavailable))
        )
    }

    @Test
    fun unknown_presentation_fails_open() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT), foreignPrefixes = setOf("+1")))
                .onIncomingCall(call(presentation = CallerPresentation.UNKNOWN))
        )
    }

    @Test
    fun null_number_with_unknown_identity_fails_open() {
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
                .onIncomingCall(call(number = null, presentation = CallerPresentation.UNKNOWN))
        )
    }

    // ---------- 4. denied permission ----------
    @Test
    fun denied_contacts_permission_never_rejects_unknown() {
        // Permission denial surfaces as ContactsUnavailable: fail open, not unknown-reject.
        val out = coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
            .onIncomingCall(call(identity = CallerIdentity.ContactsUnavailable))
        assertEquals(ScreeningOutcome.Allow, out)
        assertTrue(out !is ScreeningOutcome.SilentReject)
    }

    @Test
    fun denied_screening_role_produces_no_response_not_reject() {
        val out = coordinator(FakeSnapshots(held = false), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
            .onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
    }
}
