package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LinphoneRegistrationFieldsTest {
    private val account = SipAccount(
        displayName = "Test", username = "alice", authUsername = "a",
        password = "b|c", domain = "example.org"
    )

    private fun SipAccount.fields() = linphoneRegistrationFields(null, "")

    @Test fun changingFieldBoundariesRequiresRegistration() {
        assertNotEquals(account.fields(), account.copy(authUsername = "a|b", password = "c").fields())
        assertNotEquals(
            account.copy(authUsername = "a|", password = "").fields(),
            account.copy(password = "|").fields()
        )
        assertNotEquals(
            account.copy(password = "b", domain = "c|example.org").fields(),
            account.fields()
        )
    }

    @Test fun equivalentConfigurationCanKeepRegistration() {
        assertEquals(account.fields(), account.copy(username = "alice@example.org", authUsername = " a ").fields())
    }

    @Test fun routingAndMediaPolicyChangesRequireRegistration() {
        assertNotEquals(account.fields(), account.linphoneRegistrationFields(5061, ""))
        assertNotEquals(account.fields(), account.linphoneRegistrationFields(null, "pn-param=test"))
        assertNotEquals(account.fields(), account.copy(mediaEncryptionMandatory = true).fields())
    }
}
