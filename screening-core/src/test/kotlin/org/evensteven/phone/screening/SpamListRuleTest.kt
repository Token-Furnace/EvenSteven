package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

class SpamListRuleTest {
    private val on = ScreeningConfig(enabled = true)
    private val listed = IncomingCall("+15195550123", onBlockingSpamList = true)
    private val blocked = ScreeningDecision.Reject(RejectReason.SPAM_LIST)

    private fun rings(call: IncomingCall, config: ScreeningConfig = on) =
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call, config))

    @Test fun listedStrangerIsBlocked() = assertEquals(blocked, ScreeningRules.decide(listed, on))

    @Test fun unlistedStrangerRings() = rings(listed.copy(onBlockingSpamList = false))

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
}
