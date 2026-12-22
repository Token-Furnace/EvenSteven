package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

class CountryAndScamRuleTest {
    private val northOnly = ScreeningConfig(enabled = true, allowedCountries = setOf("CA", "US"))
    private val scamOnly = ScreeningConfig(enabled = true, rejectScamCodes = true)
    private val ring = ScreeningDecision.AllowRing
    private val foreign = ScreeningDecision.Reject(RejectReason.FOREIGN)
    private val scam = ScreeningDecision.Reject(RejectReason.SCAM_CODE)

    private fun decide(
        number: String?,
        config: ScreeningConfig,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        afterEmergency: Boolean = false,
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
    ) = ScreeningRules.decide(IncomingCall(number, presentation, identity, "CA", afterEmergency), config)

    @Test fun `nothing is blocked by default`() {
        assertEquals(ring, decide("+18765550100", ScreeningConfig()))
        assertEquals(ring, decide("+18765550100", ScreeningConfig(enabled = true)))
    }

    @Test fun `only ticked countries ring`() {
        assertEquals(ring, decide("+12125550100", northOnly))
        assertEquals(foreign, decide("+18765550100", northOnly))
        assertEquals(foreign, decide("+442079460000", northOnly))
    }

    @Test fun `contacts allowed numbers and unclear callers ring`() {
        val uk = "+442079460000"
        assertEquals(ring, decide(uk, northOnly, CallerIdentity.Saved("Ann")))
        assertEquals(ring, decide(uk, northOnly, CallerIdentity.LookupError))
        assertEquals(ring, decide(uk, northOnly.copy(explicitAllow = setOf(uk))))
        for (unclear in listOf(null, "201", "+18005550100")) assertEquals(ring, decide(unclear, northOnly))
    }

    @Test fun `scam codes block unless unticked saved or allowed`() {
        assertEquals(scam, decide("+18765550100", scamOnly))
        assertEquals(scam, decide("8765550100", scamOnly))
        assertEquals(ring, decide("+19025550100", scamOnly))
        assertEquals(ring, decide("+18765550100", scamOnly.copy(scamCodeExceptions = setOf("876"))))
        assertEquals(ring, decide("+18765550100", scamOnly, CallerIdentity.Saved("Ann")))
        // +44 876... is not area code 876.
        assertEquals(ring, decide("+448765550100", scamOnly))
    }

    @Test fun `everything rings after an emergency call`() {
        val strict = northOnly.copy(
            rejectWithheld = true, rejectUnknown = true, rejectScamCodes = true, explicitDeny = setOf("+18765550100"),
        )
        assertEquals(ring, decide("+18765550100", strict, afterEmergency = true))
        assertEquals(ring, decide(null, strict, afterEmergency = true, presentation = CallerPresentation.WITHHELD))
    }

    @Test fun `SIP needs no role and ignores contacts only`() {
        val noRole = object : RoleSnapshotSource {
            override fun snapshot(nowMs: Long): RoleSnapshot = error("SIP must not read the role")
        }
        val config = northOnly.copy(rejectUnknown = true, rejectWithheld = true)
        val coordinator = ScreeningCoordinator(noRole, { config }, { 0L })
        assertEquals(null, coordinator.sipBlockReason(IncomingCall("9025550100", homeCountry = "CA")))
        assertEquals(RejectReason.FOREIGN, coordinator.sipBlockReason(IncomingCall("+442079460000")))
        assertEquals(
            RejectReason.WITHHELD,
            coordinator.sipBlockReason(IncomingCall(null, CallerPresentation.WITHHELD)),
        )
    }

    /** The inputs as the SIP engines deliver them: From user part, and name falling back to it. */
    @Test fun `hidden and shown SIP callers from engine inputs`() {
        val noRole = object : RoleSnapshotSource {
            override fun snapshot(nowMs: Long): RoleSnapshot = error("SIP must not read the role")
        }
        fun reason(address: String, name: String, config: ScreeningConfig) =
            ScreeningCoordinator(noRole, { config }, { 0L }).sipBlockReason(
                SipCaller.incomingCall(address, name, { CallerIdentity.Unsaved }, "CA", false)
            )
        val strict = ScreeningConfig(enabled = true, rejectWithheld = true, allowedCountries = setOf("CA"))
        assertEquals(RejectReason.WITHHELD, reason("anonymous", "Anonymous", strict))
        assertEquals(RejectReason.WITHHELD, reason("", "Anonymous", strict))
        assertEquals(RejectReason.FOREIGN, reason("+442079460000", "Anonymous", strict))
        assertEquals(null, reason("9025550100", "Anonymous", strict))
        assertEquals(null, reason("alice", "alice", strict))
        assertEquals(null, reason("anonymous", "Anonymous", strict.copy(rejectWithheld = false)))
        assertEquals(null, reason("anonymous", "Anonymous", strict.copy(enabled = false)))
    }
}
