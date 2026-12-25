package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.ui.dialpad.LineAvailability
import org.evensteven.phone.ui.dialpad.LineUnavailableCause
import org.evensteven.phone.ui.dialpad.dialpadDualAvailability
import org.evensteven.phone.ui.dialpad.dialpadReasonFor
import org.evensteven.phone.ui.dialpad.sipLineAvailability
import org.evensteven.phone.ui.dialpad.simLineAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 seat (contacts card, voice): rule harness against the REAL
 * DialpadDecision.kt rules (same objects DialpadSheet uses), no Compose/Android.
 *
 * Fail-now/pass-with-fix: before the fix, ContactCardAvailability does not exist,
 * so this file does not compile; after the fix it pins the grey/reason decision
 * for every contact-card call target.
 */
class ContactCardGreyRuleTest {

    private fun sim(
        suffix: Int,
        state: SimServiceState,
        label: String = "SIM $suffix"
    ): SimLineDescriptor = SimLineDescriptor(
        id = CallLineId.Sim("com.example", "com.example.TelephonyConnectionService", "sub-$suffix", 0),
        slotIndex = suffix,
        systemLabel = label,
        serviceState = state
    )

    private fun sip(
        accountId: String,
        enabled: Boolean,
        state: RegistrationState,
        label: String = "SIP $accountId"
    ): SipLineDescriptor = SipLineDescriptor(
        accountId = accountId,
        displayName = label,
        username = "101",
        domain = "pbx.example.org",
        enabled = enabled,
        registrationState = state
    )

    private fun snapshot(
        sims: List<SimLineDescriptor> = emptyList(),
        sips: List<SipLineDescriptor> = emptyList()
    ): AvailableLinesSnapshot = AvailableLinesSnapshot(sims = sims, sips = sips)

    private fun emergency(vararg numbers: String): EmergencyNumberDetector =
        EmergencyNumberDetector { candidate -> numbers.any { it == candidate.trim() } }

    private fun line(lines: AvailableLinesSnapshot, id: CallLineId): LineAvailability =
        ContactCardAvailability.line(lines, id)

    // ------------------------------------------------------------------ per-line rows

    @Test
    fun perLineSimRulesMirrorSimLineAvailability() {
        val inService = sim(1, SimServiceState.IN_SERVICE)
        val unknown = sim(2, SimServiceState.UNKNOWN)
        val out = sim(3, SimServiceState.OUT_OF_SERVICE)
        val plane = sim(4, SimServiceState.AIRPLANE_MODE)
        val absent = sim(5, SimServiceState.SIM_ABSENT)
        val lines = snapshot(listOf(inService, unknown, out, plane, absent))

        listOf(
            inService to true,
            unknown to true,
            out to false,
            plane to false,
            absent to false
        ).forEach { (descriptor, expectedEnabled) ->
            val state = line(lines, descriptor.id)
            assertEquals(
                "sim ${descriptor.id.handleId} enablement must mirror simLineAvailability",
                expectedEnabled,
                state.enabled
            )
            assertEquals(
                "sim ${descriptor.id.handleId} reason must mirror simLineAvailability",
                simLineAvailability(descriptor),
                state
            )
        }
        assertEquals(LineUnavailableCause.SIM_NO_SERVICE, line(lines, out.id).cause)
        assertEquals(LineUnavailableCause.SIM_AIRPLANE_MODE, line(lines, plane.id).cause)
        assertEquals(LineUnavailableCause.SIM_ABSENT, line(lines, absent.id).cause)
    }

    @Test
    fun perLineSipRulesMirrorSipLineAvailability() {
        val registered = sip("on", true, RegistrationState.REGISTERED)
        val unregistered = sip("unreg", true, RegistrationState.UNREGISTERED)
        val registering = sip("reg", true, RegistrationState.REGISTERING)
        val error = sip("err", true, RegistrationState.ERROR)
        val disabled = sip("off", false, RegistrationState.REGISTERED)
        val lines = snapshot(sips = listOf(registered, unregistered, registering, error, disabled))

        listOf(
            registered to true,
            unregistered to false,
            registering to false,
            error to false,
            disabled to false
        ).forEach { (descriptor, expectedEnabled) ->
            val state = line(lines, descriptor.id)
            assertEquals(
                "SIP ${descriptor.accountId} enablement must mirror sipLineAvailability",
                expectedEnabled,
                state.enabled
            )
            assertEquals(
                "SIP ${descriptor.accountId} reason must mirror sipLineAvailability",
                sipLineAvailability(descriptor),
                state
            )
        }
        listOf(unregistered, registering, error, disabled).forEach {
            assertEquals(LineUnavailableCause.SIP_NOT_REGISTERED, line(lines, it.id).cause)
        }
    }

    @Test
    fun perLineLegacySimResolvesOnlyWhenUnique() {
        val working = sim(1, SimServiceState.IN_SERVICE)
        val lines = snapshot(listOf(working))
        val legacy = CallLineId.LegacySim("com.example.TelephonyConnectionService", "sub-1")
        assertEquals(true, line(lines, legacy).enabled)
        assertEquals(simLineAvailability(working), line(lines, legacy))

        val missing = CallLineId.LegacySim("com.example.TelephonyConnectionService", "nope")
        assertEquals(false, line(lines, missing).enabled)
        assertEquals(LineUnavailableCause.SIM_ABSENT, line(lines, missing).cause)

        // resolveLegacy is unique-only: an ambiguous legacy id is not resolved.
        val ambiguous = snapshot(listOf(working, working.copy(slotIndex = 1)))
        assertEquals(LineUnavailableCause.SIM_ABSENT, line(ambiguous, legacy).cause)
        assertFalse(line(ambiguous, legacy).enabled)
    }

    // ------------------------------------------------------------------ default call

    @Test
    fun defaultCallNoLinesGreasedWithReason() {
        val state = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(),
            emergencyDetector = emergency("911")
        )
        assertFalse(state.enabled)
        assertNotNull("a grey default call must carry a reason", state.reason)
        assertEquals(LineUnavailableCause.SIM_ABSENT, state.reason?.cause)
    }

    @Test
    fun defaultCallUsableLineEnables() {
        val simOnly = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(sims = listOf(sim(1, SimServiceState.IN_SERVICE))),
            emergencyDetector = emergency()
        )
        assertTrue(simOnly.enabled)
        assertNull(simOnly.reason)

        val sipOnly = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(sips = listOf(sip("on", true, RegistrationState.REGISTERED))),
            emergencyDetector = emergency()
        )
        assertTrue(sipOnly.enabled)
        assertNull(sipOnly.reason)

        val both = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(
                sims = listOf(sim(1, SimServiceState.OUT_OF_SERVICE)),
                sips = listOf(sip("on", true, RegistrationState.REGISTERED))
            ),
            emergencyDetector = emergency()
        )
        assertTrue("one usable transport is enough", both.enabled)
        assertNull(both.reason)
    }

    @Test
    fun defaultCallUnavailableLinesGreasedWithTheirCause() {
        val simOnly = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(sims = listOf(sim(1, SimServiceState.OUT_OF_SERVICE))),
            emergencyDetector = emergency()
        )
        assertFalse(simOnly.enabled)
        assertEquals(LineUnavailableCause.SIM_NO_SERVICE, simOnly.reason?.cause)

        val sipOnly = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(sips = listOf(sip("unreg", true, RegistrationState.UNREGISTERED))),
            emergencyDetector = emergency()
        )
        assertFalse(sipOnly.enabled)
        // dialpadReasonFor prefers the SIM line when both transports are unavailable
        // and nothing is selected (same as the dialpad), so a SIP-only account with
        // no SIM reports the SIM-absent default; the SIP row itself shows SIP_NOT_REGISTERED.
        assertEquals(LineUnavailableCause.SIM_ABSENT, sipOnly.reason?.cause)

        val mixed = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = snapshot(
                sims = listOf(sim(1, SimServiceState.AIRPLANE_MODE)),
                sips = listOf(sip("unreg", true, RegistrationState.REGISTERING))
            ),
            emergencyDetector = emergency()
        )
        assertFalse(mixed.enabled)
        assertEquals(LineUnavailableCause.SIM_AIRPLANE_MODE, mixed.reason?.cause)
    }

    @Test
    fun defaultCallSipLikeUsesSipOnly() {
        val simOnly = ContactCardAvailability.defaultCall(
            number = "alice@pbx.example.org",
            lines = snapshot(sims = listOf(sim(1, SimServiceState.IN_SERVICE))),
            emergencyDetector = emergency()
        )
        assertFalse("a SIP-looking number must not fall back to a SIM", simOnly.enabled)
        assertEquals(LineUnavailableCause.SIP_NOT_REGISTERED, simOnly.reason?.cause)

        val sipRegistered = ContactCardAvailability.defaultCall(
            number = "alice@pbx.example.org",
            lines = snapshot(
                sims = listOf(sim(1, SimServiceState.OUT_OF_SERVICE)),
                sips = listOf(sip("on", true, RegistrationState.REGISTERED))
            ),
            emergencyDetector = emergency()
        )
        assertTrue(sipRegistered.enabled)
        assertNull(sipRegistered.reason)
    }

    @Test
    fun defaultCallEmergencyNotGreyedAndBlankHasNoLineReason() {
        val emergencyNoLines = ContactCardAvailability.defaultCall(
            number = "911",
            lines = snapshot(),
            emergencyDetector = emergency("911")
        )
        assertTrue("emergency is never greyed by line state", emergencyNoLines.enabled)
        assertNull(emergencyNoLines.reason)

        val blank = ContactCardAvailability.defaultCall(
            number = "   ",
            lines = snapshot(sims = listOf(sim(1, SimServiceState.IN_SERVICE))),
            emergencyDetector = emergency()
        )
        assertFalse("a blank number cannot place a call", blank.enabled)
        assertNull("no line to blame for a blank number", blank.reason)
    }

    @Test
    fun defaultCallEmergencySipLikeWithoutSipFollowsDialpadReasonNull() {
        val state = ContactCardAvailability.defaultCall(
            number = "sip:911@pbx.example.org",
            lines = snapshot(sims = listOf(sim(1, SimServiceState.IN_SERVICE))),
            emergencyDetector = emergency("911")
        )
        // The SIP-looking emergency target has no SIP account: the dual rule greys it,
        // and dialpadReasonFor returns null for emergency numbers (same as DialpadSheet).
        assertFalse(state.enabled)
        assertNull(state.reason)
    }

    @Test
    fun defaultCallReasonAlwaysMatchesDialpadReasonForWhenGreased() {
        val lines = snapshot(
            sims = listOf(sim(1, SimServiceState.SIM_ABSENT), sim(2, SimServiceState.OUT_OF_SERVICE)),
            sips = listOf(sip("unreg", true, RegistrationState.UNREGISTERED))
        )
        val state = ContactCardAvailability.defaultCall(
            number = "+12025550101",
            lines = lines,
            emergencyDetector = emergency()
        )
        assertFalse(state.enabled)
        val expected = dialpadReasonFor(
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            selectedLineId = null,
            selectedAvailability = null,
            dualAvailability = dialpadDualAvailability(lines),
            isSipLikeInput = false,
            isEmergencyNumber = false
        )
        assertEquals(expected?.cause, state.reason?.cause)
        assertEquals(expected?.label, state.reason?.label)
    }
}