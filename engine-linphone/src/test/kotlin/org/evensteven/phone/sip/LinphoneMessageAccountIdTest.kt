package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #14: an incoming SIP MESSAGE resolves to its own line by user+domain,
 * else user-only — never to an unrelated first account. Pure resolver,
 * table-tested without a liblinphone Core (precedent:
 * [LinphoneMessageFromNameTest]).
 */
class LinphoneMessageAccountIdTest {

    private fun account(id: String, user: String, domain: String) = SipAccount(
        id = id,
        displayName = "Line $id",
        callerIdName = "",
        username = user,
        password = "secret",
        domain = domain,
    )

    private val accounts = mapOf(
        "acc-a" to account("acc-a", "alice", "atlanta.example.org"),
        "acc-b" to account("acc-b", "bob", "chicago.example.org"),
    )

    @Test
    fun exactUserAndDomainMatchWins() {
        assertEquals(
            "acc-b",
            linphoneMessageAccountId(accounts, "bob", "chicago.example.org"),
        )
    }

    @Test
    fun userOnlyMatchWhenDomainDiffers() {
        assertEquals(
            "acc-a",
            linphoneMessageAccountId(accounts, "alice", "other.example.org"),
        )
        assertEquals(
            "acc-a",
            linphoneMessageAccountId(accounts, "alice", null),
        )
    }

    @Test
    fun unknownLineResolvesNullNeverFirstAccount() {
        assertNull(linphoneMessageAccountId(accounts, "mallory", "atlanta.example.org"))
        assertNull(linphoneMessageAccountId(accounts, null, "atlanta.example.org"))
        assertNull(linphoneMessageAccountId(emptyMap(), "alice", "atlanta.example.org"))
    }
}
