package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/** #1473 repair confirm: nationally typed SMS block/allow entries match +CC senders with the phone's home country. */
class SmsCountryAwareTest {

    private fun sms(sender: String, homeCountry: String? = "GB") = IncomingSms(
        sender = sender,
        identity = CallerIdentity.Unsaved,
        homeCountry = homeCountry,
    )

    @Test fun nationalBlockEntryBlocksPlusCCSender() {
        val cfg = SmsScreeningConfig(enabled = true, explicitDeny = setOf("07400 123456"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decideSms(sms("+447400123456"), cfg),
        )
    }

    @Test fun internationalBlockEntryBlocksNationalSender() {
        val cfg = SmsScreeningConfig(enabled = true, explicitDeny = setOf("+447400123456"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decideSms(sms("07400 123456"), cfg),
        )
    }

    @Test fun nationalAllowEntryRingsPlusCCSender() {
        val cfg = SmsScreeningConfig(enabled = true, explicitAllow = setOf("07400 123456"), rejectUnknown = true)
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(sms("+447400123456"), cfg),
        )
    }

    @Test fun foreignCountryNeverMatchesLocalEntry() {
        val cfg = SmsScreeningConfig(enabled = true, explicitDeny = setOf("07400 123456"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(sms("+3312345678", "GB"), cfg),
        )
    }
}
