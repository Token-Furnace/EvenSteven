package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Service-boundary & role-state contract for :screening-core (issues #34/#35/#37).
 *
 * Placement / dependency note (verified against build.gradle.kts):
 * :screening-core declares only `api(project(":feature-api"))` plus JUnit for
 * tests, so this file imports only screening-core classes and the feature-api
 * role snapshot types in the same package. It imports no android.* and no
 * app/ sources. :telecom-sim declares no project dependencies at all (its
 * boundary checker forbids them), so the OUTGOING direction guard
 * (CallScreeningDirection.OUTGOING, which always yields
 * NO_RESPONSE_DELEGATE_TO_DEFAULT) is not importable from here; that guard is
 * pinned by the existing telecom-sim CallScreeningDecisionTest. What this
 * file pins is the screening-core side of the same delegate contract:
 * every fail-open path below ends in Allow (respond ALLOW) or NoResponse /
 * Abandon (send nothing, Telecom proceeds) -- never in a rejection built on
 * stale, revoked, ineligible, mistimed or unattributable state -- and the
 * coordinator outcome is chained through ScreeningCallResponseMapper (and,
 * where relevant, ResponseDispatcher) so the platform flag matrix is locked
 * end to end rather than per class.
 *
 * READ_CONTACTS note: in the pure layer a missing contacts permission
 * surfaces in two shapes, both pinned below -- ContactsUnavailable identity
 * (rules fail open; see the explicit-deny precedence test) and
 * screeningPermissionGranted=false in the role snapshot (coordinator sends
 * no response). The Android mapping between the permission and those shapes
 * lives in :app and is intentionally not imported here.
 */
class CallScreeningBoundaryContractTest {

    // ---- helpers (names unique to this file) ----

    private class BoundarySnapshots(private val queue: List<RoleSnapshot>) : RoleSnapshotSource {
        var calls: Int = 0
            private set

        override fun snapshot(nowMs: Long): RoleSnapshot {
            val snap = queue[minOf(calls, queue.lastIndex)]
            calls++
            return snap
        }
    }

    private class BoundaryClock(private val times: List<Long>) {
        private var index: Int = 0
        fun next(): Long = times[minOf(index++, times.lastIndex)]
    }

    private fun snap(
        takenAtMs: Long = 0,
        sdkInt: Int = 35,
        roleAvailable: Boolean = true,
        roleHeld: Boolean = true,
        ownComponentEligible: Boolean = true,
        screeningPermissionGranted: Boolean = true,
    ) = RoleSnapshot(
        takenAtMs = takenAtMs,
        sdkInt = sdkInt,
        roleAvailable = roleAvailable,
        roleHeld = roleHeld,
        ownComponentEligible = ownComponentEligible,
        screeningPermissionGranted = screeningPermissionGranted,
    )

    private fun boundaryCoordinator(
        snaps: List<RoleSnapshot>,
        config: ScreeningConfig,
        times: List<Long>,
        budgetMs: Long = 500,
        ttlMs: Long = ScreeningCoordinator.DEFAULT_SNAPSHOT_TTL_MS,
    ): ScreeningCoordinator {
        val clock = BoundaryClock(times)
        return ScreeningCoordinator(
            snapshots = BoundarySnapshots(snaps),
            configProvider = { config },
            clockMs = { clock.next() },
            snapshotTtlMs = ttlMs,
            budgetMs = budgetMs,
        )
    }

    private fun incoming(
        number: String? = "+12045550199",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number, presentation, identity)

    private fun assertResponseFlags(
        outcome: ScreeningOutcome?,
        expected: ScreeningCallResponse,
        respond: Boolean,
        disallowCall: Boolean,
        rejectCall: Boolean,
        silenceCall: Boolean,
        skipCallLog: Boolean,
        skipNotification: Boolean,
    ) {
        val response = ScreeningCallResponseMapper.map(outcome)
        assertEquals("outcome=$outcome", expected, response)
        assertEquals("outcome=$outcome respond", respond, response.respond)
        assertEquals("outcome=$outcome disallowCall", disallowCall, response.disallowCall)
        assertEquals("outcome=$outcome rejectCall", rejectCall, response.rejectCall)
        assertEquals("outcome=$outcome silenceCall", silenceCall, response.silenceCall)
        assertEquals("outcome=$outcome skipCallLog", skipCallLog, response.skipCallLog)
        assertEquals("outcome=$outcome skipNotification", skipNotification, response.skipNotification)
    }

    private fun assertAllowResponse(outcome: ScreeningOutcome?) =
        assertResponseFlags(outcome, ScreeningCallResponse.ALLOW, true, false, false, false, false, false)

    private fun assertNoResponseFlags(outcome: ScreeningOutcome?) =
        assertResponseFlags(outcome, ScreeningCallResponse.NO_RESPONSE, false, false, false, false, false, false)

    // Landed #425 semantics (Steve rule): every blocked call is complete
    // silence AND logged, so REJECT and SILENT_REJECT carry identical
    // flags (silenceCall=true, skipCallLog=false, skipNotification=true).
    // The staged suite predated #425 and expected the old table
    // (REJECT audible/notified, SILENT_REJECT skipping the log).
    private fun assertRejectFlags(outcome: ScreeningOutcome?) =
        assertResponseFlags(outcome, ScreeningCallResponse.REJECT, true, true, true, true, false, true)

    private fun assertSilentRejectFlags(outcome: ScreeningOutcome?) =
        assertResponseFlags(outcome, ScreeningCallResponse.SILENT_REJECT, true, true, true, true, false, true)

    private val denyNumber = "+12045550199"
    private val enabled = ScreeningConfig(enabled = true)
    private val denyConfig = enabled.copy(explicitDeny = setOf(denyNumber))
    private val rejectUnknownConfig = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT))

    // ---- delegate / NoResponse boundary (screening-core side of the guard) ----

    @Test
    fun no_response_outcome_from_role_loss_maps_to_non_responding_response() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(roleHeld = false)),
            config = denyConfig,
            times = listOf(0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
        assertNoResponseFlags(outcome)
    }

    @Test
    fun delegate_no_response_dispatch_sends_nothing_and_keeps_call_awaiting() {
        val dispatcher = ResponseDispatcher()
        val token = dispatcher.beginCall("boundary-delegate-1")!!
        var sent = 0

        val dispatched = dispatcher.dispatch(token, ScreeningOutcome.NoResponse) { sent++ }

        assertFalse("NoResponse must never be dispatched", dispatched)
        assertEquals(0, sent)
        assertEquals("call stays awaiting Telecom default handling", 1, dispatcher.retainedCount())
    }

    @Test
    fun evaluator_role_not_held_at_start_abandons() {
        val decision = ScreeningEvaluator(
            config = rejectUnknownConfig,
            roleHeld = { false },
            clockMs = { 0L },
            budgetMs = 500,
        ).evaluate(incoming())

        assertEquals(ScreeningDecision.Abandon, decision)
    }

    @Test
    fun evaluator_role_lost_mid_evaluation_abandons_even_when_deny_would_reject() {
        var roleCalls = 0
        val decision = ScreeningEvaluator(
            config = denyConfig,
            roleHeld = { roleCalls++; roleCalls == 1 },
            clockMs = { 0L },
            budgetMs = 500,
        ).evaluate(incoming())

        assertEquals("role loss mid-lookup abandons, never rejects", ScreeningDecision.Abandon, decision)
        assertEquals(2, roleCalls)
    }

    @Test
    fun disabled_screening_allows_despite_foreign_withheld_and_unknown_opts() {
        val config = ScreeningConfig(
            enabled = false,
            actions = rejecting(CallRule.NOT_CONTACT, CallRule.HIDDEN),
            foreignPrefixes = setOf("+1"),
            explicitDeny = setOf(denyNumber),
        )
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = config,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(presentation = CallerPresentation.WITHHELD))

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    // ---- role / permission / eligibility fail-open ----

    @Test
    fun role_not_held_at_start_no_response_never_rejects_deny() {
        val snapshots = BoundarySnapshots(listOf(snap(roleHeld = false), snap(roleHeld = false)))
        val clock = BoundaryClock(listOf(0L, 0L))
        val outcome = ScreeningCoordinator(
            snapshots = snapshots,
            configProvider = { denyConfig },
            clockMs = { clock.next() },
            budgetMs = 500,
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
        assertFalse(outcome is ScreeningOutcome.Reject || outcome is ScreeningOutcome.SilentReject)
        assertEquals("no recheck/API call after observed role loss at start", 1, snapshots.calls)
        assertNoResponseFlags(outcome)
    }

    @Test
    fun role_lost_mid_lookup_no_response_never_rejects_unknown_opt_in() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(roleHeld = true), snap(roleHeld = false)),
            config = rejectUnknownConfig,
            times = listOf(0L, 10L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
        assertNoResponseFlags(outcome)
    }

    @Test
    fun screening_permission_not_granted_at_start_no_response() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(screeningPermissionGranted = false)),
            config = denyConfig,
            times = listOf(0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
        assertNoResponseFlags(outcome)
    }

    @Test
    fun screening_permission_lost_mid_lookup_no_response() {
        val outcome = boundaryCoordinator(
            snaps = listOf(
                snap(screeningPermissionGranted = true),
                snap(screeningPermissionGranted = false),
            ),
            config = denyConfig,
            times = listOf(0L, 10L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
        assertNoResponseFlags(outcome)
    }

    @Test
    fun own_component_ineligible_at_start_no_response() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(ownComponentEligible = false)),
            config = rejectUnknownConfig,
            times = listOf(0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
    }

    @Test
    fun own_component_ineligible_mid_lookup_no_response() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(ownComponentEligible = true), snap(ownComponentEligible = false)),
            config = rejectUnknownConfig,
            times = listOf(0L, 10L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
        assertNoResponseFlags(outcome)
    }

    @Test
    fun role_not_held_and_stale_at_start_role_loss_outranks_staleness() {
        // Snapshot age at start is 6000ms (> TTL 5000) AND role is not held:
        // the authorization gate runs before the staleness fail-open, so the
        // lawful outcome is NoResponse, not Allow.
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(takenAtMs = 0, roleHeld = false)),
            config = rejectUnknownConfig,
            times = listOf(6_000L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.NoResponse, outcome)
    }

    // ---- unsupported OS / SDK boundary ----

    @Test
    fun unsupported_sdk28_fails_open_allow_even_when_role_not_held() {
        // SDK gate is checked before the role gate in current code: below
        // MIN_SDK the coordinator responds ALLOW (fail open) regardless of
        // the (meaningless below 29) held/eligible/permission fields.
        val outcome = boundaryCoordinator(
            snaps = listOf(
                snap(
                    sdkInt = 28,
                    roleHeld = false,
                    ownComponentEligible = false,
                    screeningPermissionGranted = false,
                ),
            ),
            config = denyConfig.copy(actions = rejecting(CallRule.NOT_CONTACT)),
            times = listOf(0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    @Test
    fun sdk29_exactly_min_supported_policy_applies() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(sdkInt = ScreeningRoleOptIn.MIN_SDK), snap(sdkInt = 29)),
            config = rejectUnknownConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN), outcome)
        assertSilentRejectFlags(outcome)
    }

    // ---- Samsung S20/S25 roleAvailable=false quirk (#35/#455) ----

    @Test
    fun samsung_held_unavailable_both_snapshots_still_rejects_explicit_deny_with_reject_flags() {
        val outcome = boundaryCoordinator(
            snaps = listOf(
                snap(roleAvailable = false, roleHeld = true),
                snap(roleAvailable = false, roleHeld = true),
            ),
            config = denyConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), outcome)
        assertRejectFlags(outcome)
    }

    @Test
    fun samsung_held_unavailable_silent_rejects_unknown_with_silent_flags() {
        val outcome = boundaryCoordinator(
            snaps = listOf(
                snap(roleAvailable = false, roleHeld = true),
                snap(roleAvailable = false, roleHeld = true),
            ),
            config = rejectUnknownConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN), outcome)
        assertSilentRejectFlags(outcome)
    }

    @Test
    fun samsung_availability_flip_mid_lookup_held_true_decision_stands() {
        val outcome = boundaryCoordinator(
            snaps = listOf(
                snap(roleAvailable = false, roleHeld = true),
                snap(roleAvailable = true, roleHeld = true),
            ),
            config = denyConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), outcome)
    }

    // ---- coordinator deadline boundary (inclusive) ----

    @Test
    fun coordinator_just_before_deadline_deny_reject_stands() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(takenAtMs = 0), snap(takenAtMs = 499)),
            config = denyConfig,
            times = listOf(0L, 499L),
            budgetMs = 500,
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), outcome)
        assertRejectFlags(outcome)
    }

    @Test
    fun coordinator_exactly_at_deadline_fails_open_allow_with_allow_flags() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(takenAtMs = 0), snap(takenAtMs = 500)),
            config = denyConfig,
            times = listOf(0L, 500L),
            budgetMs = 500,
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    @Test
    fun coordinator_past_deadline_fails_open_allow_never_rejects() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(takenAtMs = 0), snap(takenAtMs = 501)),
            config = denyConfig,
            times = listOf(0L, 501L),
            budgetMs = 500,
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    // ---- evaluator deadline boundary (inclusive) ----

    @Test
    fun evaluator_just_before_deadline_reject_stands() {
        val clock = BoundaryClock(listOf(1_000L, 1_499L))
        val decision = ScreeningEvaluator(
            config = denyConfig,
            roleHeld = { true },
            clockMs = { clock.next() },
            budgetMs = 500,
        ).evaluate(incoming())

        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decision)
    }

    @Test
    fun evaluator_exactly_at_deadline_allow_ring() {
        val clock = BoundaryClock(listOf(1_000L, 1_500L))
        val decision = ScreeningEvaluator(
            config = denyConfig,
            roleHeld = { true },
            clockMs = { clock.next() },
            budgetMs = 500,
        ).evaluate(incoming())

        assertEquals(ScreeningDecision.AllowRing, decision)
    }

    @Test
    fun evaluator_past_deadline_allow_ring() {
        val clock = BoundaryClock(listOf(1_000L, 1_501L))
        val decision = ScreeningEvaluator(
            config = denyConfig,
            roleHeld = { true },
            clockMs = { clock.next() },
            budgetMs = 500,
        ).evaluate(incoming())

        assertEquals(ScreeningDecision.AllowRing, decision)
    }

    // ---- snapshot TTL (staleness) boundary ----

    @Test
    fun snapshot_age_exactly_at_ttl_is_fresh_policy_stands() {
        // Age == TTL is NOT stale (check is `>` TTL): start at 5000 with a
        // snapshot taken at 0 is exactly at the boundary and still fresh.
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(takenAtMs = 0), snap(takenAtMs = 5_000)),
            config = rejectUnknownConfig,
            times = listOf(5_000L, 5_000L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN), outcome)
    }

    @Test
    fun snapshot_age_just_past_ttl_at_start_fails_open_allow() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(takenAtMs = 0), snap(takenAtMs = 5_001)),
            config = rejectUnknownConfig,
            times = listOf(5_001L, 5_001L),
        ).onIncomingCall(incoming())

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    // ---- dispatcher deadline boundary (late dispatch refused) ----

    @Test
    fun dispatcher_just_before_deadline_dispatches_once() {
        var now = 999L
        val dispatcher = ResponseDispatcher(clockMs = { now })
        val token = dispatcher.beginCall("boundary-dispatch-before", deadlineMs = 1_000L)!!
        val sent = mutableListOf<ScreeningOutcome>()

        assertTrue(dispatcher.dispatch(token, ScreeningOutcome.Allow) { sent += it })
        assertEquals(listOf(ScreeningOutcome.Allow), sent)
    }

    @Test
    fun dispatcher_exactly_at_deadline_refuses_and_sends_nothing() {
        var now = 1_000L
        val dispatcher = ResponseDispatcher(clockMs = { now })
        val token = dispatcher.beginCall("boundary-dispatch-exact", deadlineMs = 1_000L)!!
        val sent = mutableListOf<ScreeningOutcome>()

        assertFalse(dispatcher.dispatch(token, ScreeningOutcome.Allow) { sent += it })
        assertTrue(sent.isEmpty())
        assertEquals("refused late result leaves the call awaiting", 1, dispatcher.retainedCount())
    }

    // ---- contact-lookup and presentation fail-open ----

    @Test
    fun contacts_unavailable_with_reject_unknown_fails_open_allow() {
        // Missing READ_CONTACTS surfaces here as ContactsUnavailable: an
        // unattributable caller must ring, not silent-reject as "unknown".
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = rejectUnknownConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(identity = CallerIdentity.ContactsUnavailable))

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    @Test
    fun lookup_error_with_reject_unknown_fails_open_allow() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = rejectUnknownConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(identity = CallerIdentity.LookupError))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun contacts_unavailable_with_explicit_deny_rejects_explicit_deny() {
        // Truthful precedence pin (ScreeningRules doc: deny #6 outranks
        // lookup-missing #9): explicit deny matches on the number alone, an
        // app-owned list that needs no contacts permission, so it still
        // rejects when contacts are unavailable. This is the one place the
        // blanket "missing READ_CONTACTS always fails open" wording does not
        // hold in current code; see FINDINGS.md.
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = denyConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(identity = CallerIdentity.ContactsUnavailable))

        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), outcome)
        assertRejectFlags(outcome)
    }

    @Test
    fun null_number_with_reject_unknown_and_foreign_fails_open_allow() {
        val config = rejectUnknownConfig.copy(foreignPrefixes = setOf("+1"))
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = config,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(number = null))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun lone_plus_number_fails_open_allow() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = rejectUnknownConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(number = "+"))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun unknown_presentation_with_deny_number_fails_open_allow() {
        // Presentation gates run before number rules: UNKNOWN presentation
        // cannot be attributed, so even a deny-listed number rings.
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = denyConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(presentation = CallerPresentation.UNKNOWN))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun unavailable_presentation_with_deny_number_fails_open_allow() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = denyConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(presentation = CallerPresentation.UNAVAILABLE))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun withheld_without_opt_in_allows_despite_deny_number() {
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = denyConfig,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(presentation = CallerPresentation.WITHHELD))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun withheld_with_opt_in_silent_rejects_withheld_despite_deny_number() {
        // Withheld check (#3) outranks deny (#6): opted-in withheld calls
        // silent-reject as WITHHELD, not as EXPLICIT_DENY.
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = denyConfig.copy(actions = rejecting(CallRule.HIDDEN)),
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(presentation = CallerPresentation.WITHHELD))

        assertEquals(ScreeningOutcome.Reject(RejectReason.WITHHELD), outcome)
        assertSilentRejectFlags(outcome)
    }

    // ---- foreign prefix / saved contact / normalization ----

    @Test
    fun foreign_prefix_unsaved_rejects_foreign_with_reject_flags() {
        val config = enabled.copy(foreignPrefixes = setOf("+44"))
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = config,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(number = "+442071234567"))

        assertEquals(ScreeningOutcome.Reject(RejectReason.FOREIGN), outcome)
        assertRejectFlags(outcome)
    }

    @Test
    fun saved_contact_with_foreign_prefix_rings() {
        val config = enabled.copy(foreignPrefixes = setOf("+44"))
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = config,
            times = listOf(0L, 0L),
        ).onIncomingCall(
            incoming(number = "+442071234567", identity = CallerIdentity.Saved("Bug")),
        )

        assertEquals(ScreeningOutcome.Allow, outcome)
        assertAllowResponse(outcome)
    }

    @Test
    fun empty_and_plus_only_foreign_prefixes_do_not_reject_unsaved() {
        // Empty normalized prefixes are explicitly guarded in ScreeningRules;
        // they must not turn into a match-everything foreign rule.
        val config = enabled.copy(foreignPrefixes = setOf("", "+"))
        val outcome = boundaryCoordinator(
            snaps = listOf(snap(), snap()),
            config = config,
            times = listOf(0L, 0L),
        ).onIncomingCall(incoming(number = "+442071234567"))

        assertEquals(ScreeningOutcome.Allow, outcome)
    }

    @Test
    fun normalize_strips_formatting_and_keeps_leading_plus() {
        assertEquals("+12045550199", ScreeningRules.normalize("+1 (204) 555-0199"))
        assertEquals("2045550199", ScreeningRules.normalize("204-555-0199"))
        assertEquals("", ScreeningRules.normalize(null))
        assertEquals("", ScreeningRules.normalize("+"))
        assertEquals("", ScreeningRules.normalize("  "))
    }

    // ---- null outcome vs NoResponse: the fail-open distinction ----

    @Test
    fun null_outcome_maps_to_allow_response_while_no_response_maps_to_no_response() {
        // Missing outcome fails open by responding ALLOW; an explicit
        // NoResponse is the only outcome that sends nothing. Conflating the
        // two would either silence lawful fail-opens or invent a response
        // for a revoked role.
        assertAllowResponse(null)
        assertNoResponseFlags(ScreeningOutcome.NoResponse)
    }
}
