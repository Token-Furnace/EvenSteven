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
    fun exactIdWinsUnlessTier1IdentityIsDuplicated() {
        val accounts = listOf(
            entry("a", "alice", "one.example.com"),
            entry("b", "alice", "two.example.com"),
            entry("a-dup", "alice", "one.example.com")
        )
        // alice@one.example.com matches two accounts (a, a-dup): ambiguous
        // before honoring the SDK association, even though it names b.
        assertEquals(
            Result.Ambiguous(2),
            resolve("b", "alice", "one.example.com", accounts)
        )
        // No tier-1 match at an unknown domain: SDK association still wins.
        assertEquals(
            Result.Exact("a-dup"),
            resolve("a-dup", "alice", "unknown.example.com", accounts)
        )
    }

    @Test
    fun duplicateIdentityWithSdkAccountAmongDuplicatesIsAmbiguousCandidates2() {
        // #49 steps 2-3 (VM136 proof): two accounts bound to the same
        // identity, plus an unrelated third account. The SDK-associated
        // account is one of the duplicates; refusal must still happen and
        // candidates must be the match count (2), not the entry total (3).
        val accounts = listOf(
            entry("lab", "6012", "10.203.63.1"),
            entry("line-d", "6012", "10.203.63.1"),
            entry("other", "6013", "10.203.63.1")
        )
        assertEquals(
            Result.Ambiguous(2),
            resolve("lab", "6012", "10.203.63.1", accounts)
        )
        assertEquals(
            Result.Ambiguous(2),
            resolve("line-d", "6012", "10.203.63.1", accounts)
        )
        assertEquals(
            Result.Ambiguous(2),
            resolve(null, "6012", "10.203.63.1", accounts)
        )
    }

    @Test
    fun duplicateIdentityRefusalIsIdenticalWhenOrderSwapped() {
        val accounts = listOf(
            entry("lab", "6012", "10.203.63.1"),
            entry("line-d", "6012", "10.203.63.1"),
            entry("other", "6013", "10.203.63.1")
        )
        for (exactId in listOf("lab", "line-d", null)) {
            val forward = resolve(exactId, "6012", "10.203.63.1", accounts)
            val swapped = resolve(exactId, "6012", "10.203.63.1", accounts.reversed())
            assertEquals(Result.Ambiguous(2), forward)
            assertEquals(forward, swapped)
        }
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
            Result.Ambiguous(2),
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
            Result.Ambiguous(2),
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
                Result.Ambiguous(2),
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
