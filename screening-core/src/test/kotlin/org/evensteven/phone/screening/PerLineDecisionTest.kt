package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerLineDecisionTest {
    private val all = ScreeningActions.ALL_LINES
    private val hidden = IncomingCall(null, CallerPresentation.WITHHELD)
    /** Jamaica: a one-ring scam code, and outside the chosen countries. */
    private val jamaica = IncomingCall("+18765550123", homeCountry = "CA")

    private fun config(actions: ScreeningActions, enabled: Boolean = true) =
        ScreeningConfig(enabled = enabled, actions = actions, allowedCountries = setOf("CA"))

    private fun apply(action: CallAction, reason: RejectReason) = ScreeningDecision.Apply(action, reason)

    @Test
    fun `each line gets its own action`() {
        val config = config(
            ScreeningActions().with(all, CallRule.HIDDEN, CallAction.SILENT).with("sim:1", CallRule.HIDDEN, CallAction.REJECT)
        )
        assertEquals(ScreeningDecision.Reject(RejectReason.WITHHELD), ScreeningRules.decide(hidden, config, listOf("sim:1")))
        assertEquals(apply(CallAction.SILENT, RejectReason.WITHHELD), ScreeningRules.decide(hidden, config, listOf("sip:a")))
    }

    @Test
    fun `an unknown SIM gets the mildest action`() {
        val config = config(
            ScreeningActions().with("sim:1", CallRule.HIDDEN, CallAction.REJECT).with("sim:2", CallRule.HIDDEN, CallAction.OFF)
        )
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(hidden, config, listOf("sim:1", "sim:2")))
    }

    @Test
    fun `two rules match and the strictest gives action and reason`() {
        val config = config(
            ScreeningActions().with(all, CallRule.SCAM_CODE, CallAction.TONE).with(all, CallRule.COUNTRY, CallAction.SILENT_NOTIFY)
        )
        assertEquals(apply(CallAction.SILENT_NOTIFY, RejectReason.FOREIGN), ScreeningRules.decide(jamaica, config))
    }

    @Test
    fun `not in contacts needs a SIP line's own choice`() {
        val caller = IncomingCall("9025550100", homeCountry = "CA")
        val forAll = ScreeningActions().with(all, CallRule.NOT_CONTACT, CallAction.REJECT)
        val rejected = ScreeningDecision.Reject(RejectReason.UNKNOWN)
        assertEquals(rejected, ScreeningRules.decide(caller, config(forAll), listOf("sim:1")))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(caller, config(forAll), listOf("sip:a")))
        val own = forAll.with("sip:a", CallRule.NOT_CONTACT, CallAction.REJECT)
        assertEquals(rejected, ScreeningRules.decide(caller, config(own), listOf("sip:a")))
    }

    @Test
    fun `contacts, failed lookups and the emergency window always ring`() {
        val strict = config(ScreeningActions().with(all, CallRule.SCAM_CODE, CallAction.SILENT))
        listOf(
            jamaica.copy(identity = CallerIdentity.Saved("Ann")),
            jamaica.copy(identity = CallerIdentity.LookupError),
            jamaica.copy(identity = CallerIdentity.ContactsUnavailable),
            jamaica.copy(afterEmergencyCall = true),
        ).forEach { assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(it, strict)) }
    }

    @Test
    fun `the own block list refuses on every line, also with screening off`() {
        val off = config(ScreeningActions(), enabled = false).copy(explicitDeny = setOf("+18765550123"))
        assertEquals(ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY), ScreeningRules.decide(jamaica, off, listOf("sip:a")))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(hidden, off, listOf("sip:a")))
    }

    @Test
    fun `a silenced SIM call is neither refused nor given a flag Android throws on`() {
        for (action in listOf(CallAction.SILENT, CallAction.SILENT_NOTIFY)) {
            val response = ScreeningCallResponseMapper.map(ScreeningOutcome.Apply(action, RejectReason.WITHHELD))
            assertTrue(response.silenceCall)
            assertFalse(response.disallowCall || response.rejectCall || response.skipCallLog || response.skipNotification)
        }
        assertEquals(
            ScreeningCallResponse.ALLOW,
            ScreeningCallResponseMapper.map(ScreeningOutcome.Apply(CallAction.WARN, RejectReason.WITHHELD)),
        )
    }
}
