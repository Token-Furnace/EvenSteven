package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipLineDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 Part A pure availability matrix: line state -> call button state
 * (Enabled vs Grey(cause)) for every cause in the ruling:
 *  - SIP: not registered/online (UNREGISTERED / REGISTERING / ERROR / disabled)
 *  - SIP: registered -> enabled
 *  - SIM: in service / unknown -> enabled
 *  - SIM: no service -> grey
 *  - SIM: airplane mode -> grey
 *  - SIM: absent -> grey (explicit descriptor state or vanished selection)
 */
class DialpadLineAvailabilityTest {

    private val simId = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val sim2Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_2", 0)
    private val simGoneId = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_gone", 0)
    private val sipId = CallLineId.Sip("sip_lab")

    private val sim = SimLineDescriptor(simId, 0, "Carrier A", customName = "Office SIM")
    private val sim2 = SimLineDescriptor(sim2Id, 1, "Carrier B", customName = "Travel SIM")

    private fun sip(
        state: RegistrationState = RegistrationState.REGISTERED,
        enabled: Boolean = true,
        label: String = "Lab 6013"
    ) = SipLineDescriptor(
        accountId = sipId.accountId,
        displayName = label,
        username = "6013",
        domain = "pbx.local",
        enabled = enabled,
        registrationState = state
    )

    // ------------------------------------------------------------------ SIP

    @Test
    fun sip_registered_isEnabled() {
        assertEquals(
            LineAvailability(enabled = true, cause = null, label = "Lab 6013"),
            sipLineAvailability(sip(RegistrationState.REGISTERED))
        )
    }

    @Test
    fun sip_notRegistered_states_areGreyWithSipCause() {
        for (state in listOf(
            RegistrationState.UNREGISTERED,
            RegistrationState.REGISTERING,
            RegistrationState.ERROR
        )) {
            assertEquals(
                "state=$state",
                LineAvailability(
                    enabled = false,
                    cause = LineUnavailableCause.SIP_NOT_REGISTERED,
                    label = "Lab 6013"
                ),
                sipLineAvailability(sip(state))
            )
        }
    }

    @Test
    fun sip_disabled_isGreyWithSipCause() {
        assertEquals(
            LineAvailability(false, LineUnavailableCause.SIP_NOT_REGISTERED, "Lab 6013"),
            sipLineAvailability(sip(RegistrationState.REGISTERED, enabled = false))
        )
    }

    // ------------------------------------------------------------------ SIM

    @Test
    fun sim_inService_andUnknownDefault_areEnabled() {
        // Existing model default: SimLineDescriptor had no service field and
        // presence in the qualified snapshot meant callable. UNKNOWN keeps
        // that behaviour; CallRouter still refuses a vanished handle.
        assertEquals(
            LineAvailability(true, null, "Office SIM"),
            simLineAvailability(sim.copy(serviceState = SimServiceState.IN_SERVICE))
        )
        assertEquals(
            LineAvailability(true, null, "Office SIM"),
            simLineAvailability(sim.copy(serviceState = SimServiceState.UNKNOWN))
        )
        assertEquals(
            LineAvailability(true, null, "Office SIM"),
            simLineAvailability(sim) // default parameter is UNKNOWN
        )
    }

    @Test
    fun sim_noService_isGreyWithNoServiceCause() {
        assertEquals(
            LineAvailability(false, LineUnavailableCause.SIM_NO_SERVICE, "Office SIM"),
            simLineAvailability(sim.copy(serviceState = SimServiceState.OUT_OF_SERVICE))
        )
    }

    @Test
    fun sim_airplane_isGreyWithAirplaneCause() {
        assertEquals(
            LineAvailability(false, LineUnavailableCause.SIM_AIRPLANE_MODE, "Office SIM"),
            simLineAvailability(sim.copy(serviceState = SimServiceState.AIRPLANE_MODE))
        )
    }

    @Test
    fun sim_absent_isGreyWithAbsentCause() {
        assertEquals(
            LineAvailability(false, LineUnavailableCause.SIM_ABSENT, "Office SIM"),
            simLineAvailability(sim.copy(serviceState = SimServiceState.SIM_ABSENT))
        )
    }

    // -------------------------------------------------- selected line state

    @Test
    fun selectedLine_nullSelection_hasNoAvailabilityState() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim), sips = listOf(sip()))
        assertNull(selectedLineAvailability(null, lines))
    }

    @Test
    fun selectedLine_offlineSip_isGrey() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim),
            sips = listOf(sip(RegistrationState.ERROR))
        )
        assertEquals(
            LineAvailability(false, LineUnavailableCause.SIP_NOT_REGISTERED, "Lab 6013"),
            selectedLineAvailability(sipId, lines)
        )
    }

    @Test
    fun selectedLine_vanishedSip_isGrey() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim), sips = emptyList())
        val state = selectedLineAvailability(sipId, lines)
        assertTrue(state != null && !state.enabled)
        assertEquals(LineUnavailableCause.SIP_NOT_REGISTERED, state!!.cause)
    }

    @Test
    fun selectedLine_simNoService_isGrey() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim.copy(serviceState = SimServiceState.OUT_OF_SERVICE)),
            sips = listOf(sip())
        )
        assertEquals(
            LineAvailability(false, LineUnavailableCause.SIM_NO_SERVICE, "Office SIM"),
            selectedLineAvailability(simId, lines)
        )
    }

    @Test
    fun selectedLine_vanishedSim_isGreyAbsent() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim2), sips = emptyList())
        val state = selectedLineAvailability(simGoneId, lines)
        assertTrue(state != null && !state.enabled)
        assertEquals(LineUnavailableCause.SIM_ABSENT, state!!.cause)
    }

    @Test
    fun selectedLine_airplaneSim_isGrey() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim.copy(serviceState = SimServiceState.AIRPLANE_MODE)),
            sips = emptyList()
        )
        assertEquals(
            LineUnavailableCause.SIM_AIRPLANE_MODE,
            selectedLineAvailability(simId, lines)?.cause
        )
    }

    // ------------------------------------------------------- dual buttons

    @Test
    fun dualAvailability_picksFirstAvailableLine_perTransport() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(
                sim.copy(serviceState = SimServiceState.OUT_OF_SERVICE),
                sim2.copy(serviceState = SimServiceState.IN_SERVICE)
            ),
            sips = listOf(
                sip(RegistrationState.ERROR, label = "Dead"),
                sip(RegistrationState.REGISTERED, label = "Lab 6013")
            )
        )
        val dual = dialpadDualAvailability(lines)
        assertTrue(dual.sim.enabled)
        assertEquals("Travel SIM", dual.sim.label)
        assertTrue(dual.sip.enabled)
        assertEquals("Lab 6013", dual.sip.label)
    }

    @Test
    fun dualAvailability_allDown_carriesCauseAndFirstLabel() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim.copy(serviceState = SimServiceState.AIRPLANE_MODE)),
            sips = listOf(sip(RegistrationState.ERROR, label = "Lab 6013"))
        )
        val dual = dialpadDualAvailability(lines)
        assertFalse(dual.sim.enabled)
        assertEquals(LineUnavailableCause.SIM_AIRPLANE_MODE, dual.sim.cause)
        assertEquals("Office SIM", dual.sim.label)
        assertFalse(dual.sip.enabled)
        assertEquals(LineUnavailableCause.SIP_NOT_REGISTERED, dual.sip.cause)
        assertEquals("Lab 6013", dual.sip.label)
    }

    @Test
    fun dualAvailability_noLines_failClosedGrey() {
        val dual = dialpadDualAvailability(AvailableLinesSnapshot(emptyList(), emptyList()))
        assertFalse(dual.sim.enabled)
        assertEquals(LineUnavailableCause.SIM_ABSENT, dual.sim.cause)
        assertFalse(dual.sip.enabled)
        assertEquals(LineUnavailableCause.SIP_NOT_REGISTERED, dual.sip.cause)
    }

    @Test
    fun dualButtonState_greysDownSimAndOfflineSip() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim.copy(serviceState = SimServiceState.OUT_OF_SERVICE)),
            sips = listOf(sip(RegistrationState.UNREGISTERED))
        )
        assertEquals(
            DualCallButtonState(canCallSim = false, canCallSip = false),
            dialpadDualCallButtonState(
                rawNumber = "600",
                lines = lines,
                isSipLikeInput = false,
                isEmergencyNumber = false,
                forceEmergencyViaSim = false
            )
        )
    }

    @Test
    fun dualButtonState_emergencyForcedStillAllowsSimButton() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim.copy(serviceState = SimServiceState.AIRPLANE_MODE)),
            sips = listOf(sip(RegistrationState.REGISTERED))
        )
        assertEquals(
            DualCallButtonState(canCallSim = true, canCallSip = true),
            dialpadDualCallButtonState(
                rawNumber = "112",
                lines = lines,
                isSipLikeInput = false,
                isEmergencyNumber = true,
                forceEmergencyViaSim = true
            )
        )
    }

    @Test
    fun dualButtonState_registeredSipAndInServiceSim_bothEnabled() {
        val lines = AvailableLinesSnapshot(
            sims = listOf(sim.copy(serviceState = SimServiceState.IN_SERVICE)),
            sips = listOf(sip(RegistrationState.REGISTERED))
        )
        assertEquals(
            DualCallButtonState(canCallSim = true, canCallSip = true),
            dialpadDualCallButtonState(
                rawNumber = "600",
                lines = lines,
                isSipLikeInput = false,
                isEmergencyNumber = false,
                forceEmergencyViaSim = false
            )
        )
    }
}
