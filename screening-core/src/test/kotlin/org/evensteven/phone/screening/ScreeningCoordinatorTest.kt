package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks how role ownership affects screening decisions.
 */
class ScreeningCoordinatorTest {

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

    // ---- eligible path: policy applies unchanged ----
    @Test
    fun eligible_saved_rings() {
        assertEquals(ScreeningOutcome.Allow,
            coordinator().onIncomingCall(call(identity = CallerIdentity.Saved("Bug"))))
    }

    @Test
    fun eligible_unsaved_rings_by_default() {
        assertEquals(ScreeningOutcome.Allow, coordinator().onIncomingCall(call()))
    }

    @Test
    fun eligible_unsaved_silent_reject_only_opt_in() {
        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN),
            coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT))).onIncomingCall(call()))
    }

    @Test
    fun eligible_explicit_deny_rejects() {
        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(config = enabled.copy(explicitDeny = setOf("+12045550199"))).onIncomingCall(call()))
    }

    // ---- unsupported OS ----
    @Test
    fun preFloorSdkField_noLongerForcesAllow() {
        // Floor 33 (#851): a snapshot carrying sdkInt=28 is still evaluated
        // by the normal policy; the old blanket ALLOW is gone.
        val c = coordinator(FakeSnapshots(sdk = 28), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT), explicitDeny = setOf("+12045550199")))
        assertEquals(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY), c.onIncomingCall(call()))
    }

    // ---- stale snapshot ----
    @Test
    fun stale_snapshot_fails_open_allow_never_reject() {
        val c = coordinator(FakeSnapshots(stale = true), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
        val out = c.onIncomingCall(call())
        assertEquals(ScreeningOutcome.Allow, out)
        assertFalse(out is ScreeningOutcome.SilentReject || out is ScreeningOutcome.Reject)
    }

    // ---- revocation / eligibility ----
    @Test
    fun role_revoked_at_start_produces_no_response() {
        assertEquals(ScreeningOutcome.NoResponse,
            coordinator(FakeSnapshots(held = false), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT))).onIncomingCall(call()))
    }

    @Test
    fun own_component_not_eligible_produces_no_response() {
        assertEquals(ScreeningOutcome.NoResponse,
            coordinator(FakeSnapshots(ownEligible = false)).onIncomingCall(call()))
    }

    @Test
    fun role_unavailable_but_held_still_screens() {
        // Availability is no longer gated (Samsung reports
        // isRoleAvailable=false even when CALL_SCREENING is held): with
        // held+eligible+permission the default policy runs and allows.
        assertEquals(ScreeningOutcome.Allow,
            coordinator(FakeSnapshots(available = false)).onIncomingCall(call()))
    }

    @Test
    fun samsung_unavailable_but_held_screens_unsaved_reject() {
        // Samsung shape end to end: available=false, held=true, eligible,
        // permission granted, contacts-only on, unsaved caller ->
        // screening RUNS and silently rejects (previously NoResponse).
        val out = coordinator(
            FakeSnapshots(available = false, held = true),
            enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)),
        ).onIncomingCall(call())
        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN), out)
    }

    @Test
    fun unavailable_and_not_held_produces_no_response() {
        // Unchanged outcome, now via the held gate alone.
        assertEquals(ScreeningOutcome.NoResponse,
            coordinator(
                FakeSnapshots(available = false, held = false),
                enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)),
            ).onIncomingCall(call()))
    }

    @Test
    fun availability_flip_mid_lookup_does_not_block_decision() {
        // Recheck availability flips (both directions) while held stays
        // true: the policy decision stands, no spurious NoResponse.
        for ((startAvailable, afterAvailable) in listOf(false to true, true to false)) {
            val queued = ArrayDeque<RoleSnapshot>()
            queued.add(RoleSnapshot(0, 35, startAvailable, true, true))
            queued.add(RoleSnapshot(0, 35, afterAvailable, true, true))
            val out = coordinator(
                FakeSnapshots(queued = queued),
                enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)),
            ).onIncomingCall(call())
            assertEquals(
                "startAvailable=$startAvailable afterAvailable=$afterAvailable",
                ScreeningOutcome.Reject(RejectReason.UNKNOWN),
                out,
            )
        }
    }

    @Test
    fun revocation_mid_lookup_produces_no_response_never_reject() {
        val queued = ArrayDeque<RoleSnapshot>()
        queued.add(RoleSnapshot(0, 35, true, true, true))         // start: eligible
        queued.add(RoleSnapshot(0, 35, true, false, true))        // after lookup: revoked
        val out = coordinator(FakeSnapshots(queued = queued), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
            .onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
        assertFalse(out is ScreeningOutcome.Reject || out is ScreeningOutcome.SilentReject)
    }

    @Test
    fun own_component_ineligible_at_start_alone_blocks_policy() {
        // Independently discriminates the START gate: ineligible first, eligible on the
        // recheck. Without the start gate the policy would reject (config opt-in).
        val queued = ArrayDeque<RoleSnapshot>()
        queued.add(RoleSnapshot(0, 35, true, true, false))   // start: not eligible
        queued.add(RoleSnapshot(0, 35, true, true, true))    // after: eligible
        val out = coordinator(FakeSnapshots(queued = queued), enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)))
            .onIncomingCall(call())
        assertEquals(ScreeningOutcome.NoResponse, out)
        assertFalse(out is ScreeningOutcome.SilentReject)
    }

    @Test
    fun no_response_is_not_a_ring_or_reject() {
        val out = coordinator(FakeSnapshots(held = false)).onIncomingCall(call())
        assertTrue(out is ScreeningOutcome.NoResponse)
        assertFalse(out is ScreeningOutcome.Allow)
    }

    // ---- timeout (inclusive) ----
    @Test
    fun equality_deadline_fails_open_allow() {
        val times = ArrayDeque(listOf(0L, 100L, 100L))
        val c = coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)), clock = { times.removeFirst() }, budget = 100)
        assertEquals(ScreeningOutcome.Allow, c.onIncomingCall(call()))
    }

    @Test
    fun deadline_expiry_maps_to_exact_allow_flags() {
        // #36 integrated pin: a fake-clock deadline expiry must fail open
        // through the WHOLE chain (coordinator outcome AND mapped response
        // flags), even when policy would otherwise reject this exact caller.
        // Elapsed == budget pins the INCLUSIVE boundary end-to-end (a `>`
        // mutation of the deadline check must fail this test).
        val times = ArrayDeque(listOf(0L, 500L, 500L))
        val cfg = enabled.copy(explicitDeny = setOf("+12045550199"))
        val c = coordinator(config = cfg, clock = { times.removeFirst() }, budget = 500)
        val outcome = c.onIncomingCall(call(number = "+12045550199"))
        assertEquals(ScreeningOutcome.Allow, outcome)
        val mapped = ScreeningCallResponseMapper.map(outcome)
        assertEquals(ScreeningCallResponse.ALLOW, mapped)
        assertTrue(mapped.respond)
        assertFalse(mapped.disallowCall)
        assertFalse(mapped.rejectCall)
        assertFalse(mapped.silenceCall)
        assertFalse(mapped.skipCallLog)
        assertFalse(mapped.skipNotification)
    }

    @Test
    fun below_deadline_keeps_policy() {
        val times = ArrayDeque(listOf(0L, 99L, 99L))
        val c = coordinator(config = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT)), clock = { times.removeFirst() }, budget = 100)
        assertEquals(ScreeningOutcome.Reject(RejectReason.UNKNOWN), c.onIncomingCall(call()))
    }

    // ---- integrated policy fail-opens ----
    @Test
    fun integrated_policy_failopens_preserved() {
        val cfg = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT))
        assertEquals(ScreeningOutcome.Allow,
            coordinator(config = cfg).onIncomingCall(call(presentation = CallerPresentation.UNKNOWN)))
        assertEquals(ScreeningOutcome.Allow,
            coordinator(config = cfg).onIncomingCall(call(number = null)))
        assertEquals(ScreeningOutcome.Allow,
            coordinator(config = cfg).onIncomingCall(call(number = "+")))
        assertEquals(ScreeningOutcome.Allow,
            coordinator(config = cfg).onIncomingCall(call(identity = CallerIdentity.LookupError)))
        assertEquals(ScreeningOutcome.Allow,
            coordinator(config = cfg).onIncomingCall(call(identity = CallerIdentity.ContactsUnavailable)))
    }

    // ---- role gateway retained in the integrated module ----
    @Test
    fun gateway_sdk_is_informational_denied_granted() {
        // Floor 33 (#851): the gateway's sdkInt no longer gates; the state is
        // decided by held/available only.
        val g = FakeRoleGateway(sdkInt = 28)
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED, o.state())
        assertNotNull(o.requestIntent())
        g.sdkInt = 35
        assertEquals(ScreeningOptInState.DENIED, o.state())
        g.held += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        assertEquals(ScreeningOptInState.GRANTED, o.state())
        assertNull("no relaunch when granted", o.requestIntent())
    }

    @Test
    fun gateway_no_intent_until_explicitly_requested() {
        val g = FakeRoleGateway()
        val o = ScreeningRoleOptIn(g)
        o.state(); o.onResume(); o.onActivityResult()
        assertEquals(0, g.intentCalls)
        assertNotNull(o.requestIntent())
        assertEquals(1, g.intentCalls)
    }

    @Test
    fun gateway_roles_are_independent() {
        val g = FakeRoleGateway(held = mutableSetOf(ScreeningRoleOptIn.ROLE_DIALER))
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED, o.state())
        assertTrue(o.dialerRoleHeld())
        assertFalse(o.smsRoleHeld())
        g.held += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        assertEquals(ScreeningOptInState.GRANTED, o.state())
        g.held -= ScreeningRoleOptIn.ROLE_DIALER
        assertEquals(ScreeningOptInState.GRANTED, o.onResume())
    }

    @Test
    fun gateway_unavailable_samsung_shape() {
        // Samsung: isRoleAvailable(CALL_SCREENING)=false while the role is
        // grantable/held. Not held -> DENIED_VIA_SETTINGS with no intent
        // ever created; held -> GRANTED despite unavailable.
        val g = FakeRoleGateway()
        g.available.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED_VIA_SETTINGS, o.state())
        assertNull(o.requestIntent())
        assertEquals(0, g.intentCalls)
        g.held += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        assertEquals(ScreeningOptInState.GRANTED, o.state())
        assertEquals(ScreeningOptInState.GRANTED, o.onResume())
        assertNull("no relaunch when granted", o.requestIntent())
        assertEquals(0, g.intentCalls)
    }

    @Test
    fun production_manifest_registers_one_screening_service() {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val manifest = java.io.File(requireNotNull(System.getenv("EVENSTEVEN_MANIFEST")))
        val document = factory.newDocumentBuilder().parse(manifest)
        val android = "http://schemas.android.com/apk/res/android"
        val services = document.getElementsByTagName("service")
        val screening = mutableListOf<org.w3c.dom.Element>()
        var boundByTelecom = 0
        for (index in 0 until services.length) {
            val service = services.item(index) as org.w3c.dom.Element
            if (service.getAttributeNS(android, "permission") == "android.permission.BIND_SCREENING_SERVICE") {
                boundByTelecom++
            }
            val actions = service.getElementsByTagName("action")
            for (i in 0 until actions.length) {
                val action = actions.item(i) as org.w3c.dom.Element
                if (action.getAttributeNS(android, "name") == "android.telecom.CallScreeningService") {
                    screening += service
                }
            }
        }
        assertEquals("exactly one screening service", 1, screening.size)
        assertEquals("only Telecom may bind the screening service", 1, boundByTelecom)
        val service = screening.single()
        assertEquals(
            ".telecom.ScreeningCallScreeningService",
            service.getAttributeNS(android, "name"),
        )
        assertEquals(
            "android.permission.BIND_SCREENING_SERVICE",
            service.getAttributeNS(android, "permission"),
        )
        assertEquals("platform binds an exported service", "true", service.getAttributeNS(android, "exported"))
        val application = document.getElementsByTagName("application").item(0) as org.w3c.dom.Element
        val appLabel = application.getAttributeNS(android, "label")
        assertEquals("app uses the build-specific label", "\${appLabel}", appLabel)
        assertEquals("screening reuses the app label", appLabel, service.getAttributeNS(android, "label"))
    }

    private class FakeRoleGateway(
        override var sdkInt: Int = 35,
        val available: MutableSet<String> = mutableSetOf(
            ScreeningRoleOptIn.ROLE_CALL_SCREENING, ScreeningRoleOptIn.ROLE_DIALER, ScreeningRoleOptIn.ROLE_SMS
        ),
        val held: MutableSet<String> = mutableSetOf(),
    ) : RoleGateway {
        var intentCalls = 0
        override fun isRoleAvailable(role: String) = role in available
        override fun isRoleHeld(role: String) = role in held
        override fun createRequestIntent(role: String): Any? {
            intentCalls++
            return if (role in available) "intent:$role" else null
        }
    }
}
