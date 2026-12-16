package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbiguousLineTest {
    private val account = SipRoutingLine(
        "shared", "alpha.invalid", true, RoutingRegistrationState.REGISTERED, "", "A"
    )
    private val sip = RoutingLineRef.SipRef(account.accountId)
    private val sim = RoutingLineRef.SimRef("sim:c|h", "h")
    private val card = SimRoutingLine(sim.storageKey, sim.handleId)

    private fun route(lines: RoutingSnapshot, line: RoutingLineRef, emergency: Boolean = false) =
        RoutingPolicyEngine.route(
            if (emergency) "911" else "12345", line, lines, RoutingPolicyInput()
        ) { emergency }

    private fun assertUnavailable(lines: RoutingSnapshot, line: RoutingLineRef) {
        assertTrue(route(lines, line) is RoutingOutcome.Rejected)
        assertFalse(RoutingPolicyEngine.isLineSelectable(line, lines))
        assertEquals(
            RoutingLineRef.None,
            RoutingPolicyEngine.validateSelectedLine(line, lines, hasEverSelectedLine = true)
        )
        assertEquals(
            RoutingLineRef.None,
            RoutingPolicyEngine.validateSelectedLine(RoutingLineRef.None, lines, hasEverSelectedLine = false)
        )
        assertEquals(
            RoutingTapOutcome.AskUser,
            RoutingPolicyEngine.resolveListTap(
                "12345", RoutingTapKind.FAVORITE, line, line, lines, RoutingPolicyInput()
            ) { false }
        )
    }

    @Test fun duplicateSipAccountIsUnavailableRegardlessOfOrderOrState() {
        val other = account.copy(domain = "beta.invalid", effectiveLabel = "B")
        for (duplicate in listOf(
            other, other.copy(enabled = false), other.copy(registrationState = RoutingRegistrationState.ERROR)
        )) {
            assertUnavailable(RoutingSnapshot(emptyList(), listOf(account, duplicate)), sip)
            assertUnavailable(RoutingSnapshot(emptyList(), listOf(duplicate, account)), sip)
        }
    }

    @Test fun duplicateSimIsUnavailableForOrdinaryCalls() {
        assertUnavailable(RoutingSnapshot(listOf(card, card), emptyList()), sim)
    }

    @Test fun duplicateInventoryPreservesEmergencyCellularPreference() {
        val first = SimRoutingLine("sim:c|first", "first")
        val lines = RoutingSnapshot(listOf(first, card, card), listOf(account, account))
        assertEquals(RoutingOutcome.Cellular(card, "911", true), route(lines, sim, true))
        assertEquals(RoutingOutcome.EmergencyCellular(first, "911"), route(lines, sip, true))
        assertEquals(
            RoutingTapOutcome.Dial(sim),
            RoutingPolicyEngine.resolveListTap(
                "911", RoutingTapKind.RECENT, sip, sim, lines, RoutingPolicyInput()
            ) { true }
        )
    }

    @Test fun unrelatedDuplicateDoesNotDisableUniqueSelection() {
        val other = account.copy(accountId = "unique")
        val lines = RoutingSnapshot(listOf(card), listOf(account, account, other))
        assertEquals(RoutingOutcome.Cellular(card, "12345", false), route(lines, sim))
        val decision = route(lines, RoutingLineRef.SipRef(other.accountId)) as RoutingOutcome.SipCall
        assertEquals("sip:12345@alpha.invalid", decision.target)
    }
}
