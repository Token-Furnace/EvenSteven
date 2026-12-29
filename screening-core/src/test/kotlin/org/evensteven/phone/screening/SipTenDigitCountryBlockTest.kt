package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #957 cause 2: a ten-digit SIP caller whose country the phone cannot read
 * (SIP lines carry no trusted numbering region, homeCountry = null) must still
 * be refused by the country block, while callers whose country cannot be told
 * keep ringing.
 */
class SipTenDigitCountryBlockTest {

    private val gbOnly = ScreeningConfig(
        enabled = true,
        allowedCountries = setOf("GB"),
        actions = rejecting(CallRule.COUNTRY),
    )

    private fun decide(
        number: String?,
        config: ScreeningConfig = gbOnly,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        recentlyDialled: Boolean = false,
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        afterEmergency: Boolean = false,
    ): ScreeningDecision = ScreeningRules.decide(
        IncomingCall(
            number = number,
            presentation = presentation,
            identity = identity,
            homeCountry = null,
            afterEmergencyCall = afterEmergency,
            recentlyDialled = recentlyDialled,
        ),
        config,
        listOf("sip:office"),
    )

    @Test fun `ten-digit North American SIP caller is refused when its country may not ring`() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.FOREIGN),
            decide("9025550117"),
        )
    }

    @Test fun `ten-digit caller with a plus keeps being refused the same way`() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.FOREIGN),
            decide("+19025550117"),
        )
    }

    @Test fun `allowed country caller rings`() {
        assertEquals(ScreeningDecision.AllowRing, decide("+442079460123"))
        assertEquals(ScreeningDecision.AllowRing, decide("442079460123"))
    }

    @Test fun `PBX extension rings`() {
        assertEquals(ScreeningDecision.AllowRing, decide("636"))
        assertEquals(ScreeningDecision.AllowRing, decide("alice"))
        assertEquals(ScreeningDecision.AllowRing, decide(null))
    }

    @Test fun `callers whose country cannot be told ring`() {
        // Toll-free belongs to no country.
        assertEquals(ScreeningDecision.AllowRing, decide("8005550100"))
        assertEquals(ScreeningDecision.AllowRing, decide("+18005550100"))
        // Unassigned area code.
        assertEquals(ScreeningDecision.AllowRing, decide("5555550100"))
        // Short, lone plus, letters.
        assertEquals(ScreeningDecision.AllowRing, decide("+"))
        assertEquals(ScreeningDecision.AllowRing, decide("12345"))
    }

    @Test fun `recently dialled saved contact and allow list still ring`() {
        assertEquals(ScreeningDecision.AllowRing, decide("9025550117", recentlyDialled = true))
        assertEquals(ScreeningDecision.AllowRing, decide("9025550117", identity = CallerIdentity.Saved("Ann")))
        assertEquals(ScreeningDecision.AllowRing, decide("9025550117", identity = CallerIdentity.ContactsUnavailable))
        assertEquals(ScreeningDecision.AllowRing, decide("9025550117", identity = CallerIdentity.LookupError))
        assertEquals(
            ScreeningDecision.AllowRing,
            decide("9025550117", config = gbOnly.copy(explicitAllow = setOf("9025550117"))),
        )
    }

    @Test fun `emergency window rings everything`() {
        assertEquals(
            ScreeningDecision.AllowRing,
            decide("9025550117", afterEmergency = true),
        )
    }

    @Test fun `hidden caller still refused`() {
        assertEquals(
            ScreeningDecision.Reject(RejectReason.WITHHELD),
            decide(null, presentation = CallerPresentation.WITHHELD, config = gbOnly.copy(actions = rejecting(CallRule.HIDDEN))),
        )
    }

    @Test fun `scam code ten digits refused without a region`() {
        val scamOnly = ScreeningConfig(enabled = true, actions = rejecting(CallRule.SCAM_CODE))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SCAM_CODE),
            decide("8765550100", config = scamOnly),
        )
        assertEquals(
            ScreeningDecision.Reject(RejectReason.SCAM_CODE),
            decide("+18765550100", config = scamOnly),
        )
        // +44 876... is not area code 876.
        assertEquals(ScreeningDecision.AllowRing, decide("448765550100", config = scamOnly))
    }

    @Test fun `ten digits outside North America keep the region reading`() {
        // A German home country reads national forms; ten digits stay unattributable there.
        val german = ScreeningConfig(enabled = true, allowedCountries = setOf("DE"), actions = rejecting(CallRule.COUNTRY))
        val decided = ScreeningRules.decide(
            IncomingCall(number = "9025550117", identity = CallerIdentity.Unsaved, homeCountry = "DE"),
            german,
            listOf("sip:office"),
        )
        assertEquals(ScreeningDecision.AllowRing, decided)
    }
}
