package org.evensteven.phone.sms

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1153 plain-words pins for role-absent refusals: the lost phone role (SIM
 * invisible) and the lost SMS role must read in plain words naming the cause
 * (and the fix), never the internal category echoed back.
 */
class PhoneRoleFailureTextTest {

    @Test
    fun aLostPhoneRoleNamesTheCauseAndTheFix() {
        val words = carrierFailureText(
            VoipMessageSendResult.Failed("phone_role_not_held"), "Failed", "Not confirmed",
        )
        assertTrue("cause named", words.contains("EvenSteven is not the default phone app"))
        assertTrue("fix offered", words.contains("set EvenSteven as default phone app"))
        assertTrue("failure label kept", words.startsWith("Failed"))
    }

    @Test
    fun anEntryGateRoleLostReadsLikeTheLostSmsRole() {
        assertEquals(
            "Failed (EvenSteven is not the SMS app)",
            carrierFailureText(VoipMessageSendResult.Failed("role_lost"), "Failed", "Not confirmed"),
        )
    }

    @Test
    fun aGenericPictureRefusalKeepsItsCategoryWords() {
        assertEquals(
            "Failed (picture not sent)",
            carrierFailureText(VoipMessageSendResult.Failed("picture_not_sent"), "Failed", "Not confirmed"),
        )
    }
}
