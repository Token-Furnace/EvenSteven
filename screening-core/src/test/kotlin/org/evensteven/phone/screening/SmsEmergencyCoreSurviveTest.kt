package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * OBS5 cross-check: protected emergency core senders SURVIVE SMS reject rules
 * with an ACTUAL matching deny installed per positive core - the exemption is
 * the only reason AllowRing. Controls show the deny would reject without the
 * exemption (non-core same-prefix form, or home-less bare core). Unknown-locale
 * fail-safe cores protect LOOKUP/REPORT only, NOT SMS filtering deny.
 */
class SmsEmergencyCoreSurviveTest {

    private fun decide(sender: String, deny: Set<String>, home: String? = null) =
        ScreeningRules.decideSms(
            IncomingSms(sender, homeCountry = home),
            SmsScreeningConfig(enabled = true, explicitDeny = deny),
        )

    @Test
    fun globalEmergencySurvivesMatchingDeny() {
        assertEquals(ScreeningDecision.AllowRing, decide("911", setOf("911")))
        assertEquals(ScreeningDecision.AllowRing, decide("0911", setOf("0911")))
        assertEquals(ScreeningDecision.AllowRing, decide("1911", setOf("1911")))
        // control: non-core longer form starting 911 stays denied
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("9115550143", setOf("9115550143")))
    }

    @Test
    fun knownLocalCoresSurviveMatchingDeny() {
        assertEquals(ScreeningDecision.AllowRing, decide("133", setOf("133"), home = "CL"))
        assertEquals(ScreeningDecision.AllowRing, decide("131", setOf("131"), home = "CL"))
        assertEquals(ScreeningDecision.AllowRing, decide("0133", setOf("0133"), home = "CL"))
        assertEquals(ScreeningDecision.AllowRing, decide("123", setOf("123"), home = "CO"))
        assertEquals(ScreeningDecision.AllowRing, decide("57123", setOf("57123"), home = "US"))
        assertEquals(ScreeningDecision.AllowRing, decide("56133", setOf("56133"), home = "US"))
        // control: same bare core without the line's home country is not exempt -> deny rejects
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("133", setOf("133")))
        // control: longer form merely starting with a local core stays denied
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("1335550143", setOf("1335550143"), home = "CL"))
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("56133012345", setOf("56133012345"), home = "US"))
    }

    @Test
    fun unknownCoreShapedNotExemptFromDeny() {
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("4826", setOf("4826")))
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("47", setOf("47")))
    }

    @Test
    fun ordinaryShortCodeRetainsExistingPolicy() {
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), decide("55500", setOf("55500")))
    }
}
