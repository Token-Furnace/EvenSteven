package org.evensteven.phone.sip

import org.evensteven.phone.sip.IncomingAccountBinder.Entry
import org.evensteven.phone.sip.IncomingAccountBinder.Result
import org.junit.Assert.assertEquals
import org.junit.Test

class IncomingAccountBinderTest {

    private fun entry(id: String, user: String, domain: String) = Entry(id, user, domain)

    private fun resolve(
        exactId: String?,
        toUser: String?,
        toDomain: String?,
        accounts: List<Entry>
    ): Result = IncomingAccountBinder.resolve(exactId, toUser, toDomain, accounts)

    @Test
    fun exactIdBeatsAmbiguousAddress() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "alice", "two.example.com"),
            entry("a-dup", "alice", "one.example.com")
        )
        assertEquals(
            Result.Exact("b"),
            resolve("b", "alice", "one.example.com", accounts)
        )
        assertEquals(
            Result.Exact("a-dup"),
            resolve("a-dup", "alice", "unknown.example.com", accounts)
        )
    }

    @Test
    fun unknownOrBlankExactIdFallsThroughToAddressLadder() {
        val accounts = listOf(entry("a", "alice", "one.example.com"))
        assertEquals(Result.Exact("a"), resolve("missing", "alice", "one.example.com", accounts))
        assertEquals(Result.Exact("a"), resolve("  ", "alice", "one.example.com", accounts))
        assertEquals(Result.Exact("a"), resolve(null, "alice", "one.example.com", accounts))
    }

    @Test
    fun tier1UniqueMatchIsExact() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "bob", "one.example.com")
        )
        assertEquals(Result.Exact("a"), resolve(null, "alice", "one.example.com", accounts))
    }

    @Test
    fun twoDomainsOneUsernamePicksDomainMatch() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "alice", "two.example.com")
        )
        assertEquals(Result.Exact("b"), resolve(null, "alice", "two.example.com", accounts))
        assertEquals(Result.Exact("a"), resolve(null, "alice", "one.example.com", accounts))
    }

    @Test
    fun unknownDomainSameUserIsAmbiguous() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "alice", "two.example.com")
        )
        assertEquals(
            Result.Ambiguous,
            resolve(null, "alice", "unknown.example.com", accounts)
        )
    }

    @Test
    fun singleSameUserUnknownDomainIsExactViaTier2() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "bob", "two.example.com")
        )
        assertEquals(
            Result.Exact("a"),
            resolve(null, "alice", "unknown.example.com", accounts)
        )
    }

    @Test
    fun duplicateUserAtDomainIsAmbiguous() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("a-dup", "alice", "one.example.com")
        )
        assertEquals(
            Result.Ambiguous,
            resolve(null, "alice", "one.example.com", accounts)
        )
    }

    @Test
    fun unknownOrBlankToIsUnresolved() {
        val accounts = listOf(entry("a", "alice", "one.example.com"))
        assertEquals(Result.Unresolved, resolve(null, null, "one.example.com", accounts))
        assertEquals(Result.Unresolved, resolve(null, "", "one.example.com", accounts))
        assertEquals(Result.Unresolved, resolve(null, "  ", "one.example.com", accounts))
        assertEquals(Result.Unresolved, resolve(null, "mallory", "one.example.com", accounts))
        assertEquals(Result.Unresolved, resolve(null, "alice", "one.example.com", emptyList()))
    }

    @Test
    fun domainMatchIgnoresCaseButUsernameIsCaseSensitive() {
        // Preserves the former tier-1 comparisons exactly:
        // domain equals(ignoreCase = true), username == (case-sensitive).
        val accounts = listOf(entry("a", "alice", "One.Example.COM"))
        assertEquals(Result.Exact("a"), resolve(null, "alice", "one.example.com", accounts))
        assertEquals(Result.Unresolved, resolve(null, "ALICE", "one.example.com", accounts))
    }

    @Test
    fun resultIsIdenticalUnderInputShuffling() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "alice", "two.example.com"),
            entry("c", "bob", "one.example.com")
        )
        val orderings = listOf(
            accounts,
            accounts.reversed(),
            listOf(accounts[1], accounts[2], accounts[0]),
            listOf(accounts[2], accounts[0], accounts[1])
        )
        for (ordering in orderings) {
            assertEquals(
                Result.Exact("b"),
                resolve(null, "alice", "two.example.com", ordering)
            )
            assertEquals(
                Result.Ambiguous,
                resolve(null, "alice", "unknown.example.com", ordering)
            )
            assertEquals(
                Result.Exact("a"),
                resolve("a", "alice", "unknown.example.com", ordering)
            )
            assertEquals(
                Result.Unresolved,
                resolve(null, "mallory", "one.example.com", ordering)
            )
        }
    }
}
