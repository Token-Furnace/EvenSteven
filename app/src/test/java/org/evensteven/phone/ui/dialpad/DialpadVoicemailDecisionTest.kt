package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipLineDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1461 acceptance 1: unit test of the hold-`1` voicemail decision.
 * SIM line, SIP line with and without a number, non-empty field, no usable line.
 */
class DialpadVoicemailDecisionTest {

    private val simId = CallLineId.Sim("com.android.phone", "c", "sim_sub_1", 0)
    private val sipId = CallLineId.Sip("sip_pbx_1")

    private fun sim(state: SimServiceState = SimServiceState.IN_SERVICE) = SimLineDescriptor(
        id = simId,
        slotIndex = 0,
        systemLabel = "Carrier A",
        serviceState = state
    )

    private fun sip(voicemailNumber: String = "", registered: Boolean = true) = SipLineDescriptor(
        accountId = sipId.accountId,
        displayName = "Local PBX",
        username = "101",
        domain = "pbx.local",
        enabled = true,
        registrationState = if (registered) RegistrationState.REGISTERED else RegistrationState.UNREGISTERED,
        voicemailNumber = voicemailNumber
    )

    @Test
    fun simLine_placesVoicemailUriOnThatLine() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim()), sips = emptyList())
        val action = decideVoicemailCall(fieldEmpty = true, lines = lines, selectedLineId = simId)
        val call = action as DialAction.PlaceVoicemailCall
        assertEquals("voicemail:", call.number)
        assertEquals(simId, call.lineId)
    }

    @Test
    fun sipLineWithNumber_dialsStoredValueOnThatAccountOnly() {
        val lines = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(sip(voicemailNumber = "*97")))
        val action = decideVoicemailCall(fieldEmpty = true, lines = lines, selectedLineId = sipId)
        val call = action as DialAction.PlaceVoicemailCall
        assertEquals("*97", call.number)
        assertEquals(sipId, call.lineId)
    }

    @Test
    fun sipLineWithoutNumber_showsClearMessage() {
        val lines = AvailableLinesSnapshot(sims = emptyList(), sips = listOf(sip()))
        val action = decideVoicemailCall(fieldEmpty = true, lines = lines, selectedLineId = sipId)
        val message = action as DialAction.ShowVoicemailMessage
        assertEquals(org.evensteven.phone.R.string.voicemail_number_not_set, message.messageRes)
        assertTrue(message.label.isNotBlank())
    }

    @Test
    fun nonEmptyField_changesNothing() {
        val lines = AvailableLinesSnapshot(sims = listOf(sim()), sips = emptyList())
        val action = decideVoicemailCall(fieldEmpty = false, lines = lines, selectedLineId = simId)
        assertEquals(DialAction.None, action)
    }

    @Test
    fun twoSipAccounts_keepDifferentValues_dialOnlySelected() {
        val sip2Id = CallLineId.Sip("sip_pbx_2")
        val sip2 = SipLineDescriptor(
            accountId = sip2Id.accountId,
            displayName = "PBX Two",
            username = "202",
            domain = "pbx2.local",
            enabled = true,
            registrationState = RegistrationState.REGISTERED,
            voicemailNumber = "*98"
        )
        val lines = AvailableLinesSnapshot(
            sims = emptyList(),
            sips = listOf(sip(voicemailNumber = "*97"), sip2)
        )
        val action = decideVoicemailCall(fieldEmpty = true, lines = lines, selectedLineId = sip2Id)
        val call = action as DialAction.PlaceVoicemailCall
        assertEquals("*98", call.number)
        assertEquals(sip2Id, call.lineId)
    }

    @Test
    fun noUsableLine_showsMessageNeverSilent() {
        val lines = AvailableLinesSnapshot(sims = emptyList(), sips = emptyList())
        val action = decideVoicemailCall(fieldEmpty = true, lines = lines, selectedLineId = null)
        val message = action as DialAction.ShowVoicemailMessage
        assertEquals(org.evensteven.phone.R.string.route_err_no_line, message.messageRes)
    }
}
