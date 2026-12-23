package org.evensteven.phone.screening

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookupBudgetTest {
    @Test fun `a quick lookup gives its result`() {
        assertEquals("found", LookupBudget(10_000).within("fallback") { "found" })
    }

    @Test fun `a failing lookup gives the fallback`() {
        assertEquals("fallback", LookupBudget(10_000).within("fallback") { error("provider died") })
    }

    @Test fun `hanging lookups share one limit`() {
        val never = CountDownLatch(1)
        val start = System.nanoTime()
        val budget = LookupBudget(100)
        assertEquals("fallback", budget.within("fallback") { never.await(); "late" })
        var secondRan = false
        assertEquals("fallback", budget.within("fallback") { secondRan = true; "late" })
        assertEquals(false, secondRan)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5_000)
    }

    @Test fun `a caller whose lookups hang rings unless the number is blocked`() {
        val call = IncomingCall(
            number = "+442079460000",
            presentation = CallerPresentation.ALLOWED,
            identity = LookupBudget(0).within<CallerIdentity>(CallerIdentity.LookupError) { CallerIdentity.Unsaved },
            recentlyDialled = LookupBudget(0).within(true) { false },
        )
        val config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call, config))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call, config.copy(explicitDeny = setOf("+442079460000"))),
        )
    }
}
