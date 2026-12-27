package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/** A sender delivered without `+` must still match a `+` entry with the same digits. */
class SmsSenderWithoutPlusTest {
    private fun decide(config: SmsScreeningConfig) = ScreeningRules.decideSms(
        IncomingSms("447700900123", homeCountry = "US"),
        config,
    )

    @Test
    fun blocked() = assertEquals(
        ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
        decide(SmsScreeningConfig(enabled = true, explicitDeny = setOf("+447700900123"))),
    )

    @Test
    fun allowed() = assertEquals(
        ScreeningDecision.AllowRing,
        decide(SmsScreeningConfig(enabled = true, rejectUnknown = true, explicitAllow = setOf("+447700900123"))),
    )
}
