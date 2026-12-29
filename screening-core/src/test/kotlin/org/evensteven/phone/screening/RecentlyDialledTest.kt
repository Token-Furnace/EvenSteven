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
        assertTrue(RecentlyDialled.contains(listOf("5550100"), "+19025550100", "CA"))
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
        val strict = SmsScreeningConfig(enabled = true, rejectUnknown = true, foreignPrefixes = setOf("44"))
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

    @Test fun `ru trunk callback recognised with region`() {
        assertTrue(RecentlyDialled.contains(listOf("8 912 345-67-89"), "+79123456789", "RU"))
    }

    @Test fun `national dialled matches international caller for probe pairs`() {
        val pairs = listOf(
            "GB" to ("020 7946 0018" to "+442079460018"),
            "IE" to ("061 234 567" to "+35361234567"),
            "DE" to ("030 123456" to "+4930123456"),
            "FR" to ("01 23 45 67 89" to "+33123456789"),
            "AU" to ("02 9374 4000" to "+61293744000"),
            "IN" to ("011 2345 6789" to "+911123456789"),
            "BR" to ("11 2345 6789" to "+551123456789"),
            "CN" to ("10 1234 5678" to "+861012345678"),
            "JP" to ("03 1234 5678" to "+81312345678"),
            "ZA" to ("011 234 5678" to "+27112345678"),
            "NG" to ("01 234 5678" to "+23412345678"),
            "RU" to ("8 912 345-67-89" to "+79123456789"),
            "MX" to ("55 1234 5678" to "+525512345678"),
            "DK" to ("32 12 34 56" to "+4532123456"),
            "US" to ("202 555 0100" to "+12025550100"),
        )
        for ((region, pair) in pairs) {
            val (dialled, caller) = pair
            assertTrue("$region $dialled $caller", RecentlyDialled.contains(listOf(dialled), caller, region))
        }
    }

    @Test fun `cross country negative and ambiguous no region stays separate`() {
        // dialled GB national must never recognise FR international same suffix
        assertFalse(RecentlyDialled.contains(listOf("020 7946 0000"), "+332079460000", "GB"))
        // ambiguous no-region stays separate (no region, no +, cannot be attributed)
        assertFalse(RecentlyDialled.contains(listOf("8 912 345-67-89"), "+79123456789", null))
        assertFalse(RecentlyDialled.contains(listOf("8 912 345-67-89"), "+79123456789"))
    }

    @Test fun `a suffix without an origin does not establish a callback`() {
        // #1458: the old suffix rule let a French caller bypass a strict rule
        // after dialling a British number. A known origin still joins both forms.
        for (caller in listOf("+332079460000", "+442079460000")) {
            assertFalse(RecentlyDialled.contains(listOf("020 7946 0000"), caller))
        }
        assertFalse(RecentlyDialled.contains(listOf("020 7946 0000"), "+332079460000", "GB"))
        assertTrue(RecentlyDialled.contains(listOf("020 7946 0000"), "+442079460000", "GB"))
        assertTrue(RecentlyDialled.contains(listOf("011442079460000"), "+442079460000", "CA"))
    }
}
