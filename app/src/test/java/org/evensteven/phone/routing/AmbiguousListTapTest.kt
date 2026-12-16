package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Test

class AmbiguousListTapTest {
    private val card = SimRoutingLine("sim:primary", "primary")
    private val mobile = RoutingLineRef.SimRef(card.storageKey, card.handleId)
    private val account = SipRoutingLine(
        "work", "office.invalid", true, RoutingRegistrationState.REGISTERED, "", "Work"
    )
    private val internet = RoutingLineRef.SipRef(account.accountId)

    private fun checkTaps(lines: RoutingSnapshot, ambiguous: RoutingLineRef, healthy: RoutingLineRef) {
        fun tap(kind: RoutingTapKind, behavior: RoutingListTapBehavior) =
            RoutingPolicyEngine.resolveListTap(
                "12345", kind, ambiguous, healthy, lines, RoutingPolicyInput(listTapBehavior = behavior)
            ) { false }

        // A favorite pins its own line even when the default policy prefers the active line.
        for (behavior in RoutingListTapBehavior.entries) {
            assertEquals(behavior.name, RoutingTapOutcome.AskUser, tap(RoutingTapKind.FAVORITE, behavior))
        }
        val smart = RoutingListTapBehavior.SMART_REMEMBER
        assertEquals(RoutingTapOutcome.AskUser, tap(RoutingTapKind.RECENT, smart))
        assertEquals(RoutingTapOutcome.Dial(healthy), tap(RoutingTapKind.CONTACT, smart))
    }

    @Test fun duplicateSimRequiresAChoiceEvenWithSipSelected() {
        checkTaps(RoutingSnapshot(listOf(card, card), listOf(account)), mobile, internet)
    }

    @Test fun duplicateSipRequiresAChoiceEvenWithSimSelected() {
        val other = account.copy(domain = "branch.invalid")
        for (accounts in listOf(listOf(account, other), listOf(other, account))) {
            checkTaps(RoutingSnapshot(listOf(card), accounts), internet, mobile)
        }
    }
}
