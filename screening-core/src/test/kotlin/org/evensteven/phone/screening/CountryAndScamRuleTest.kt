package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

class CountryAndScamRuleTest {
    private val northOnly = ScreeningConfig(enabled = true, allowedCountries = setOf("CA", "US"), actions = rejecting())
    private val scamOnly = ScreeningConfig(enabled = true, actions = rejecting(CallRule.SCAM_CODE))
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
        // Switched on without a choice, a match rings with a warning.
        assertEquals(
            ScreeningDecision.Apply(CallAction.WARN, RejectReason.SCAM_CODE),
            decide("+18765550100", ScreeningConfig(enabled = true)),
        )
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
            actions = rejecting(CallRule.HIDDEN, CallRule.NOT_CONTACT, CallRule.SCAM_CODE), explicitDeny = setOf("+18765550100"),
        )
        assertEquals(ring, decide("+18765550100", strict, afterEmergency = true))
        assertEquals(ring, decide(null, strict, afterEmergency = true, presentation = CallerPresentation.WITHHELD))
    }

    @Test fun `SIP needs no role and ignores contacts only`() {
        val noRole = object : RoleSnapshotSource {
            override fun snapshot(nowMs: Long): RoleSnapshot = error("SIP must not read the role")
        }
        val config = northOnly.copy(actions = rejecting(CallRule.NOT_CONTACT, CallRule.HIDDEN))
        val coordinator = ScreeningCoordinator(noRole, { config }, { 0L })
        assertEquals(null, (coordinator.decideSip(IncomingCall("9025550100", homeCountry = "CA"), "sip:office") as? ScreeningDecision.Reject)?.reason)
        assertEquals(RejectReason.FOREIGN, (coordinator.decideSip(IncomingCall("+442079460000"), "sip:office") as? ScreeningDecision.Reject)?.reason)
        assertEquals(
            RejectReason.WITHHELD,
            (coordinator.decideSip(IncomingCall(null, CallerPresentation.WITHHELD), "sip:office") as? ScreeningDecision.Reject)?.reason,
        )
    }

    /** The inputs as the SIP engines deliver them: From user part, and name falling back to it. */
    @Test fun `hidden and shown SIP callers from engine inputs`() {
        val noRole = object : RoleSnapshotSource {
            override fun snapshot(nowMs: Long): RoleSnapshot = error("SIP must not read the role")
        }
        fun reason(address: String, name: String, config: ScreeningConfig) =
            ScreeningCoordinator(noRole, { config }, { 0L }).decideSip(
                SipCaller.incomingCall(address, name, { CallerIdentity.Unsaved }, "CA", false),
                "sip:office",
            ).let { it as? ScreeningDecision.Reject }?.reason
        val strict = ScreeningConfig(enabled = true, actions = rejecting(CallRule.HIDDEN), allowedCountries = setOf("CA"))
        assertEquals(RejectReason.WITHHELD, reason("anonymous", "Anonymous", strict))
        assertEquals(RejectReason.WITHHELD, reason("", "Anonymous", strict))
        assertEquals(RejectReason.FOREIGN, reason("+442079460000", "Anonymous", strict))
        assertEquals(null, reason("9025550100", "Anonymous", strict))
        assertEquals(null, reason("alice", "alice", strict))
        assertEquals(null, reason("anonymous", "Anonymous", strict.copy(actions = rejecting())))
        assertEquals(null, reason("anonymous", "Anonymous", strict.copy(enabled = false)))
    }
}
