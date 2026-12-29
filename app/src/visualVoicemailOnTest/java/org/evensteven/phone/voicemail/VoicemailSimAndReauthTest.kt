package org.evensteven.phone.voicemail

import org.evensteven.voicemail.omtp.ActivationReply
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicemailSimAndReauthTest {
    private val login = ActivationReply.Ready("imap.example.invalid", 143, "user", "first")

    @Test
    fun aFailedSimLookupDeletesNothing() = assertFalse(simGone(null, 1))

    @Test
    fun anotherSimListedFirstDeletesNothing() = assertFalse(simGone(listOf(2, 1), 1))

    @Test
    fun removingOurSimDeletes() {
        assertTrue(simGone(listOf(2), 1))
        assertTrue(simGone(emptyList(), 1))
    }

    @Test
    fun aNewPasswordNeedsNoNewConsent() {
        assertFalse(needsNewConsent(login, login.copy(password = "second")))
        assertFalse(needsNewConsent(null, login))
    }

    @Test
    fun aSisterServerOfTheSameCarrierNeedsNoNewConsent() {
        val west = login.copy(host = "vvmvwest.mobility.ca")
        assertFalse(needsNewConsent(west, west.copy(host = "vvmveast.mobility.ca", password = "second")))
        for (other in listOf("mobility.ca", "vvm.mobility.ca.example.invalid", "vvmveast.immobility.ca", "192.0.2.7")) {
            assertTrue(other, needsNewConsent(west, west.copy(host = other)))
        }
        assertTrue(needsNewConsent(west.copy(host = "a.co.uk"), west.copy(host = "b.co.uk")))
        assertTrue(needsNewConsent(west.copy(host = "192.0.2.7"), west.copy(host = "198.0.2.7")))
        assertTrue(needsNewConsent(west, west.copy(port = 993)))
    }

    @Test
    fun anotherServerOrPortNeedsNewConsent() {
        assertTrue(needsNewConsent(login, login.copy(host = "imap.other.invalid")))
        assertTrue(needsNewConsent(login, login.copy(port = 993)))
    }
}
