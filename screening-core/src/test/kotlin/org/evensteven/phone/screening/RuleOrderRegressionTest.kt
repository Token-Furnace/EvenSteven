package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite for CRITICAL PATH #34-#37/#498:
 * - allow-before-reject / deny-before-allow precedence
 * - persistence round-trip: see :data ScreeningConfigCodecRuleOrderTest
 * - fail-safe NoResponse / timeout / disabled / unavailable identity handling
 *
 * Pure JVM JUnit4; no android.* deps.
 */
class RuleOrderRegressionTest {

    // -------------------- helpers --------------------

    private class FakeSnapshots(
        var sdk: Int = 35,
        var available: Boolean = true,
        var held: Boolean = true,
        var ownEligible: Boolean = true,
        var screeningPermissionGranted: Boolean = true,
        var stale: Boolean = false,
        val queued: ArrayDeque<RoleSnapshot> = ArrayDeque(),
    ) : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot {
            queued.removeFirstOrNull()?.let { return it }
            return RoleSnapshot(
                takenAtMs = if (stale) nowMs - 10_000 else nowMs,
                sdkInt = sdk,
                roleAvailable = available,
                roleHeld = held,
                ownComponentEligible = ownEligible,
                screeningPermissionGranted = screeningPermissionGranted,
            )
        }
    }

    private fun call(
        number: String? = "+12045550199",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number, presentation, identity)

    private fun coordinator(
        snapshots: FakeSnapshots = FakeSnapshots(),
        config: ScreeningConfig = ScreeningConfig(enabled = true),
        clock: () -> Long = { 0L },
        budget: Long = 500L,
    ) = ScreeningCoordinator(snapshots, { config }, clock, budgetMs = budget)

    // -------------------- precedence / allow-before-reject --------------------

    @Test
    fun disabledFeatureFailsOpenEvenWithRejectRules() {
        val cfg = ScreeningConfig(
            enabled = false,
            actions = rejecting(CallRule.NOT_CONTACT, CallRule.HIDDEN),
            foreignPrefixes = setOf("+1"),
        )
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(), cfg))
        assertEquals(ScreeningOutcome.Allow, coordinator(config = cfg).onIncomingCall(call()))
    }

    @Test
    fun ownBlockListAppliesWhileScreeningIsOff() {
        val cfg = ScreeningConfig(enabled = false, actions = rejecting(CallRule.NOT_CONTACT), explicitDeny = setOf("+12045550199"))
        val denied = call().copy(number = "2045550199")
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), ScreeningRules.decide(denied, cfg))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(denied.copy(afterEmergencyCall = true), cfg))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(denied.copy(number = "2045550198"), cfg))
    }

    @Test
    fun explicitDenyBeatsExplicitAllowAndSavedContact() {
        val cfg = ScreeningConfig(
            enabled = true,
            explicitDeny = setOf("+12045550199"),
            explicitAllow = setOf("+12045550199"),
        )
        val c = call(identity = CallerIdentity.Saved("Alice"))
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), ScreeningRules.decide(c, cfg))
        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), coordinator(config = cfg).onIncomingCall(c))
    }

    @Test
    fun explicitAllowBeatsUnknownRejectAndForeignPrefix() {
        val cfg = ScreeningConfig(
            enabled = true,
            actions = rejecting(CallRule.NOT_CONTACT),
            foreignPrefixes = setOf("+1"),
            explicitAllow = setOf("+12045550199"),
        )
        val c = call(identity = CallerIdentity.Unsaved)
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(c, cfg))
        assertEquals(ScreeningOutcome.Allow, coordinator(config = cfg).onIncomingCall(c))
    }

    @Test
    fun savedContactAllowedEvenWhenUnknownRejectEnabled() {
        val cfg = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT))
        val c = call(identity = CallerIdentity.Saved("Bob"))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(c, cfg))
        assertEquals(ScreeningOutcome.Allow, coordinator(config = cfg).onIncomingCall(c))
    }

    @Test
    fun unknownCallerRejectedOnlyWhenOptedIn() {
        val on = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT))
        val off = ScreeningConfig(enabled = true, actions = rejecting())
        assertEquals(ScreeningDecision.Reject(RejectReason.UNKNOWN), ScreeningRules.decide(call(), on))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(), off))
    }

    @Test
    fun withheldPresentationGateRunsBeforeNumberRules() {
        val cfg = ScreeningConfig(
            enabled = true,
            actions = rejecting(),
            explicitDeny = setOf("+12045550199"),
        )
        val c = call(presentation = CallerPresentation.WITHHELD)
        // Withheld + not opted in fails open to allow, even though number is on deny list.
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(c, cfg))
    }

    @Test
    fun withheldPresentationRejectsOnlyWhenOptedIn() {
        val on = ScreeningConfig(enabled = true, actions = rejecting(CallRule.HIDDEN))
        val off = ScreeningConfig(enabled = true, actions = rejecting())
        val c = call(presentation = CallerPresentation.WITHHELD)
        assertEquals(ScreeningDecision.Reject(RejectReason.WITHHELD), ScreeningRules.decide(c, on))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(c, off))
    }

    @Test
    fun unknownOrUnavailablePresentationFailsOpenBeforeNumberRules() {
        val cfg = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT), explicitDeny = setOf("+12045550199"))
        assertEquals(ScreeningDecision.AllowRing,
            ScreeningRules.decide(call(presentation = CallerPresentation.UNKNOWN), cfg))
        assertEquals(ScreeningDecision.AllowRing,
            ScreeningRules.decide(call(presentation = CallerPresentation.UNAVAILABLE), cfg))
    }

    @Test
    fun foreignPrefixRejectsOnlyWhenNotExplicitlyAllowed() {
        val cfg = ScreeningConfig(enabled = true, foreignPrefixes = setOf("+44"))
        val uk = call(number = "+447911123456")
        assertEquals(ScreeningDecision.Reject(RejectReason.FOREIGN), ScreeningRules.decide(uk, cfg))
        val allowed = cfg.copy(explicitAllow = setOf("+447911123456"))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(uk, allowed))
    }

    @Test
    fun denyAndAllowMatchOnNormalizedDigits() {
        // Same digit string after normalize() + removePrefix("+") matches regardless of formatting.
        val cfg = ScreeningConfig(enabled = true, explicitDeny = setOf(" (204) 555-0199 "))
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call(number = "204-555-0199"), cfg))
        // Explicit allow also matches on normalized digits and outranks unknown-reject.
        val allowCfg = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT), explicitAllow = setOf("+1 204 555 0199"))
        assertEquals(ScreeningDecision.AllowRing,
            ScreeningRules.decide(call(number = "+1 (204) 555-0199", identity = CallerIdentity.Unsaved), allowCfg))
        // NANP canonicalization (#36/#455, device-proven on S25 Leg4):
        // +1 trunk form and bare national form now equate, so a
        // 10-digit deny entry also blocks the +1-presented caller.
        // (The staged suite predated #455 and asserted exact-digit
        // matching only; expectation updated to landed semantics.)
        val mismatch = ScreeningConfig(enabled = true, explicitDeny = setOf("2045550199"))
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call(number = "+12045550199"), mismatch))
    }

    // -------------------- fail-safe / NoResponse / timeout --------------------

    @Test
    fun roleNotHeldAtStartReturnsNoResponse() {
        val out = coordinator(
            snapshots = FakeSnapshots(held = false),
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)),
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
    }

    @Test
    fun roleLostMidLookupReturnsNoResponseNeverReject() {
        val times = ArrayDeque(listOf(0L, 10L, 10L)) // start, afterNow(for after snapshot), afterNow(for budget)
        val snaps = FakeSnapshots(queued = ArrayDeque(listOf(
            RoleSnapshot(0, 35, roleAvailable = true, roleHeld = true, ownComponentEligible = true, screeningPermissionGranted = true),
            RoleSnapshot(10, 35, roleAvailable = true, roleHeld = false, ownComponentEligible = true, screeningPermissionGranted = true),
        )))
        val out = ScreeningCoordinator(snaps, { ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)) }, { times.removeFirst() }, budgetMs = 500)
            .onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
    }

    @Test
    fun screeningPermissionLostReturnsNoResponse() {
        val out = coordinator(
            snapshots = FakeSnapshots(screeningPermissionGranted = false),
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)),
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
    }

    @Test
    fun staleSnapshotFailsOpenToAllowNotReject() {
        val out = coordinator(
            snapshots = FakeSnapshots(stale = true),
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT), explicitDeny = setOf("+12045550199")),
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.Allow, out)
    }

    @Test
    fun deadlineReachedFailsOpenToAllow() {
        val times = ArrayDeque(listOf(0L, 500L, 500L)) // start=0, afterNow=500 => elapsed >= budget
        val out = ScreeningCoordinator(
            FakeSnapshots(),
            { ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)) },
            { times.removeFirst() },
            budgetMs = 500,
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.Allow, out)
    }

    @Test
    fun deadlineNotReachedKeepsPolicyDecision() {
        val times = ArrayDeque(listOf(0L, 100L, 100L))
        val out = ScreeningCoordinator(
            FakeSnapshots(),
            { ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)) },
            { times.removeFirst() },
            budgetMs = 500,
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN), out)
    }

    @Test
    fun contactsUnavailableOrLookupErrorFailsOpen() {
        val cfg = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(identity = CallerIdentity.ContactsUnavailable), cfg))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(identity = CallerIdentity.LookupError), cfg))
    }

    @Test
    fun nullOrLonePlusNumberFailsOpen() {
        val cfg = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT), explicitDeny = setOf("1"))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(number = null), cfg))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(number = "+"), cfg))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(number = ""), cfg))
    }

    @Test
    fun evaluatorAbandonsWhenRoleLostAndFailsOpenOnTimeout() {
        var now = 0L
        var held = true
        val eval = ScreeningEvaluator(
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)),
            roleHeld = { held },
            clockMs = { now },
            budgetMs = 100,
        )
        // role lost before evaluation
        held = false
        assertEquals(ScreeningDecision.Abandon, eval.evaluate(call()))
        // role held but over budget -> allow
        held = true
        now = 0L
        val eval2 = ScreeningEvaluator(
            config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)),
            roleHeld = { true },
            clockMs = { val t = now; now += 200; t }, // start 0, end 200
            budgetMs = 100,
        )
        assertEquals(ScreeningDecision.AllowRing, eval2.evaluate(call()))
    }

    @Test
    fun responseDispatcherNoResponseAndLateResultAreFailSafe() {
        var sent = 0
        var now = 0L
        val d = ResponseDispatcher(clockMs = { now })
        val token = d.beginCall("c1", deadlineMs = 100L)
        assertTrue(token != null)
        // NoResponse sends nothing
        assertFalse(d.dispatch(token!!, ScreeningOutcome.NoResponse) { sent++ })
        assertEquals(0, sent)
        // late result after deadline refused
        now = 200L
        assertFalse(d.dispatch(token, ScreeningOutcome.Allow) { sent++ })
        assertEquals(0, sent)
        // state still retained until endCall; endCall works
        assertEquals(1, d.retainedCount())
        assertTrue(d.endCall(token))
        assertEquals(0, d.retainedCount())
    }

    @Test
    fun responseDispatcherStaleGenerationAndDoubleDispatchRefused() {
        var sent = 0
        val d = ResponseDispatcher(clockMs = { 0L })
        val t1 = d.beginCall("c1")!!
        assertTrue(d.endCall(t1))
        val t2 = d.beginCall("c1")!!
        // stale generation must not dispatch
        assertFalse(d.dispatch(t1, ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY)) { sent++ })
        assertEquals(0, sent)
        // current dispatch works once
        assertTrue(d.dispatch(t2, ScreeningOutcome.Allow) { sent++ })
        assertFalse(d.dispatch(t2, ScreeningOutcome.Allow) { sent++ })
        assertEquals(1, sent)
    }
}
