package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentlyDialledTest {
    @Test fun `a dialled form matches the delivered form`() {
        for ((dialled, caller) in listOf(
            "902-555-0100" to "+19025550100",
            "5550100" to "+19025550100",
            "*67 902 555 0100" to "9025550100",
            "020 7946 0000" to "+442079460000",
            "011442079460000" to "+442079460000",
            "9025550100,,123#" to "+19025550100",
            "201" to "201",
        )) assertTrue("$dialled $caller", RecentlyDialled.contains(listOf(dialled), caller))
    }

    @Test fun `other numbers do not match`() {
        for ((dialled, caller) in listOf(
            "9025550100" to "9025550101",
            "100" to "9025550100",
            "+442079460000" to "+12079460000",
            "" to "9025550100",
            "000" to "0",
        )) assertFalse("$dialled $caller", RecentlyDialled.contains(listOf(dialled), caller))
        assertFalse(RecentlyDialled.contains(listOf("9025550100"), null))
    }

    @Test fun `somebody the user just called rings unless blocked by number`() {
        val strict = ScreeningConfig(
            enabled = true, actions = rejecting(CallRule.NOT_CONTACT, CallRule.SCAM_CODE), allowedCountries = setOf("CA"),
        )
        val callBack = IncomingCall("+18765550100", recentlyDialled = true)
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(callBack, strict))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(callBack, strict.copy(explicitDeny = setOf("+18765550100"))),
        )
        assertEquals(
            ScreeningDecision.Reject(RejectReason.UNKNOWN),
            ScreeningRules.decide(callBack.copy(recentlyDialled = false), strict),
        )
    }

    @Test fun `reject unknown lets login codes through`() {
        val strict = SmsScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT), foreignPrefixes = setOf("44"))
        fun decide(sender: String, config: SmsScreeningConfig = strict) =
            ScreeningRules.decideSms(IncomingSms(sender), config)
        for (code in listOf("729", "44398", "262966", "19000123", "Auth0")) {
            assertEquals(code, ScreeningDecision.AllowRing, decide(code))
        }
        for (number in listOf("+4412345", "9025550100", "+19025550100")) {
            assertTrue(number, decide(number) != ScreeningDecision.AllowRing)
        }
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            decide("262966", strict.copy(explicitDeny = setOf("262966"))),
        )
    }

    @Test fun `a stored SIP address gives the number that was dialled`() {
        for (dialled in listOf("sip:9025550100@pbx.example", "sip:*679025550100@pbx.example", "9025550100,,123#")) {
            assertTrue(dialled, RecentlyDialled.contains(listOfNotNull(SipCaller.dialledNumber(dialled)), "+19025550100"))
        }
        assertEquals(null, SipCaller.dialledNumber("sip:alice2@pbx.example"))
    }
}
