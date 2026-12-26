package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

class SpamListRuleTest {
    private val list = CallRule.spamList("a1")
    private val other = CallRule.spamList("b2")
    private val on = ScreeningConfig(enabled = true, actions = ScreeningActions().with("all", list, CallAction.REJECT))
    private val listed = IncomingCall("+15195550123", spamLists = listOf(list))
    private val blocked = ScreeningDecision.Reject(RejectReason.SPAM_LIST)

    private fun rings(call: IncomingCall, config: ScreeningConfig = on) =
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call, config))

    @Test fun listedStrangerIsBlocked() = assertEquals(blocked, ScreeningRules.decide(listed, on))

    @Test fun unlistedStrangerRings() = rings(listed.copy(spamLists = emptyList()))

    @Test fun screeningOffRings() = rings(listed, ScreeningConfig(enabled = false))

    @Test fun contactRings() = rings(listed.copy(identity = CallerIdentity.Saved("Ann")))

    @Test fun failedContactLookupRings() {
        rings(listed.copy(identity = CallerIdentity.LookupError))
        rings(listed.copy(identity = CallerIdentity.ContactsUnavailable))
    }

    @Test fun allowedNumberRings() = rings(listed, on.copy(explicitAllow = setOf("519-555-0123")))

    @Test fun callbackAfterEmergencyCallRings() = rings(listed.copy(afterEmergencyCall = true))

    @Test fun ownBlockListIsTheReasonShown() = assertEquals(
        ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
        ScreeningRules.decide(listed, on.copy(explicitDeny = setOf("5195550123"))),
    )

    @Test fun everyActionWorksOnASimAndASipLine() {
        for (line in listOf("sim:1", "sip:a")) for (action in CallAction.entries) {
            val config = on.copy(actions = on.actions.with(line, list, action))
            val expected = when (action) {
                CallAction.OFF -> ScreeningDecision.AllowRing
                CallAction.REJECT -> blocked
                else -> ScreeningDecision.Apply(action, RejectReason.SPAM_LIST)
            }
            assertEquals(expected, ScreeningRules.decide(listed, config, listOf(line)))
            assertEquals(blocked, ScreeningRules.decide(listed, config, listOf("sip:other")))
        }
    }

    @Test fun strictestListWinsAndAnUntouchedListWarns() {
        val both = listed.copy(spamLists = listOf(other, list))
        assertEquals(blocked, ScreeningRules.decide(both, on))
        assertEquals(
            ScreeningDecision.Apply(CallAction.WARN, RejectReason.SPAM_LIST),
            ScreeningRules.decide(both, on.copy(actions = on.actions.with("sip:a", list, CallAction.OFF)), listOf("sip:a")),
        )
    }

    @Test fun whileTheSimIsUnknownTheMildestChoiceApplies() {
        val config = on.copy(actions = on.actions.with("sim:2", list, CallAction.TONE))
        assertEquals(
            ScreeningDecision.Apply(CallAction.TONE, RejectReason.SPAM_LIST),
            ScreeningRules.decide(listed, config, listOf("sim:1", "sim:2")),
        )
    }
}
