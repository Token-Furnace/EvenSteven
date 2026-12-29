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
    fun anotherServerOrPortNeedsNewConsent() {
        assertTrue(needsNewConsent(login, login.copy(host = "other.example.invalid")))
        assertTrue(needsNewConsent(login, login.copy(port = 993)))
    }
}
