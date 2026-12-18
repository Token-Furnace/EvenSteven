package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #36 (PR1): per-number allow/deny precedence over contacts identity,
 * presentation/foreign gates, live config changes, and contact deletion.
 */
class ScreeningPrecedenceTest {

    private class FakeSnapshots : RoleSnapshotSource {
        override fun snapshot(nowMs: Long): RoleSnapshot = RoleSnapshot(
            takenAtMs = nowMs,
            sdkInt = 35,
            roleAvailable = true,
            roleHeld = true,
            ownComponentEligible = true,
        )
    }

    private val enabled = ScreeningConfig(enabled = true)

    private fun call(
        number: String? = "+12045550199",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number, presentation, identity)

    private fun coordinator(
        configProvider: () -> ScreeningConfig = { enabled },
    ) = ScreeningCoordinator(FakeSnapshots(), configProvider, { 0L }, budgetMs = 500)

    private fun coordinator(config: ScreeningConfig) = coordinator { config }

    // ---------- explicit deny beats saved identity ----------

    @Test
    fun saved_contact_on_explicit_deny_is_rejected() {
        val cfg = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingCall(call(identity = CallerIdentity.Saved("Bug")))
        )
        // Formatted deny entries normalize to the same digits.
        val formatted = enabled.copy(explicitDeny = setOf("1 (204) 555-0199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(formatted).onIncomingCall(call(identity = CallerIdentity.Saved("Bug")))
        )
    }

    @Test
    fun nanp_forms_equate_in_allow_deny_matching() {
        // Device-proven on S25 (#36): trunk presents +1-prefixed 11-digit
        // numbers while users block the 10-digit national form. Both
        // directions must match; non-NANP numbers are unaffected.
        val nationalDeny = enabled.copy(explicitDeny = setOf("2045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(nationalDeny).onIncomingCall(call(number = "+12045550199")),
        )
        val intlDeny = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(intlDeny).onIncomingCall(call(number = "2045550199")),
        )
        val bare11Deny = enabled.copy(explicitDeny = setOf("12045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(bare11Deny).onIncomingCall(call(number = "2045550199")),
        )
        // Allow side canonicalizes identically (beats contacts-only).
        val nationalAllow = enabled.copy(
            rejectUnknown = true,
            explicitAllow = setOf("2045550199"),
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(nationalAllow).onIncomingCall(call(number = "+12045550199")),
        )
        // Non-NANP: a +44 entry must NOT match the bare national number.
        val ukDeny = enabled.copy(explicitDeny = setOf("+442071234567"))
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(ukDeny).onIncomingCall(call(number = "2071234567")),
        )
    }

    @Test
    fun deny_wins_over_allow_on_overlap() {
        val cfg = enabled.copy(
            explicitDeny = setOf("+12045550199"),
            explicitAllow = setOf("+12045550199"),
        )
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingCall(call(identity = CallerIdentity.Saved("Bug")))
        )
    }

    // ---------- explicit allow beats contacts-only and foreign ----------

    @Test
    fun unsaved_on_explicit_allow_rings_despite_contacts_only() {
        val cfg = enabled.copy(
            rejectUnknown = true,
            explicitAllow = setOf("+12045550199"),
        )
        assertEquals(ScreeningOutcome.Allow, coordinator(cfg).onIncomingCall(call()))
    }

    @Test
    fun explicit_allow_rings_despite_foreign_prefix() {
        val cfg = enabled.copy(
            explicitAllow = setOf("+12045550199"),
            foreignPrefixes = setOf("+1"),
        )
        assertEquals(ScreeningOutcome.Allow, coordinator(cfg).onIncomingCall(call()))
    }

    // ---------- presentation gates stay first ----------

    @Test
    fun withheld_rejects_only_when_opted_in() {
        val withheld = call(presentation = CallerPresentation.WITHHELD)
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
            coordinator(enabled.copy(rejectWithheld = true, rejectUnknown = true))
                .onIncomingCall(withheld)
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(enabled.copy(rejectUnknown = true)).onIncomingCall(withheld)
        )
    }

    @Test
    fun withheld_gate_precedes_deny_and_allow_lists() {
        // A withheld call carries no matchable number: the gate at
        // ScreeningRules.decide returns before normalization, so a deny entry
        // for the (absent) number can never reject it...
        val cfg = enabled.copy(
            explicitDeny = setOf("+12045550199"),
            explicitAllow = setOf("+12045550199"),
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingCall(call(presentation = CallerPresentation.WITHHELD))
        )
        // ...even for a null/empty number that a "" deny entry would match
        // after normalization.
        for (number in listOf(null, "")) {
            assertEquals(
                ScreeningOutcome.Allow,
                coordinator(enabled.copy(explicitDeny = setOf("")))
                    .onIncomingCall(call(number = number, presentation = CallerPresentation.WITHHELD))
            )
        }

        // reject-withheld alone decides: it wins over both lists.
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
            coordinator(cfg.copy(rejectWithheld = true))
                .onIncomingCall(call(presentation = CallerPresentation.WITHHELD))
        )
        // The allow list is unreachable for a withheld call too.
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.WITHHELD),
            coordinator(enabled.copy(rejectWithheld = true, explicitAllow = setOf("+12045550199")))
                .onIncomingCall(call(presentation = CallerPresentation.WITHHELD))
        )
    }

    @Test
    fun deny_applies_before_contacts_unavailable_but_presentation_gates_first() {
        val cfg = enabled.copy(explicitDeny = setOf("+12045550199"))
        // Number-certain deny does not depend on the contacts identity.
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            coordinator(cfg).onIncomingCall(call(identity = CallerIdentity.ContactsUnavailable))
        )
        // Unattributable presentation still fails open ahead of number rules.
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(cfg).onIncomingCall(call(presentation = CallerPresentation.UNKNOWN))
        )
    }

    // ---------- foreign prefixes (normalized like deny lists) ----------

    @Test
    fun foreign_prefix_rejects_only_when_listed() {
        val uk = call(number = "+44 20 7123 4567")
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.FOREIGN),
            coordinator(enabled.copy(foreignPrefixes = setOf(" +44 "))).onIncomingCall(uk)
        )
        assertEquals(
            ScreeningOutcome.Allow,
            coordinator(enabled).onIncomingCall(uk)
        )
        // Digit-string form matches through the same normalize().
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.FOREIGN),
            coordinator(enabled.copy(foreignPrefixes = setOf("0044")))
                .onIncomingCall(call(number = "00442071234567"))
        )
    }

    // ---------- contact deleted between calls (same coordinator) ----------

    @Test
    fun saved_then_deleted_then_saved_on_same_coordinator() {
        val cfg = enabled.copy(rejectUnknown = true)
        val c = coordinator(cfg)
        val number = "+12045550199"

        assertEquals(
            ScreeningOutcome.Allow,
            c.onIncomingCall(call(number, identity = CallerIdentity.Saved("Bug")))
        )
        // Contact deleted: the same number is now a confirmed unsaved caller.
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            c.onIncomingCall(call(number, identity = CallerIdentity.Unsaved))
        )
        // Contact re-added: rings again, no sticky state.
        assertEquals(
            ScreeningOutcome.Allow,
            c.onIncomingCall(call(number, identity = CallerIdentity.Saved("Bug")))
        )
    }

    // ---------- live config through the provider ----------

    @Test
    fun config_provider_change_takes_effect_on_same_coordinator() {
        var current = enabled
        val c = coordinator { current }

        assertEquals(ScreeningOutcome.Allow, c.onIncomingCall(call()))

        current = enabled.copy(rejectUnknown = true)
        assertEquals(
            ScreeningOutcome.SilentReject(RejectReason.UNKNOWN),
            c.onIncomingCall(call())
        )

        current = enabled.copy(explicitDeny = setOf("+12045550199"))
        assertEquals(
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            c.onIncomingCall(call())
        )

        current = enabled
        assertEquals(ScreeningOutcome.Allow, c.onIncomingCall(call()))
    }
}
