package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1449: the reflected-self-copy gate. A provider-reflected copy of our own
 * outgoing text claims our own identity as From and carries our outgoing body;
 * it must be recognised before any peer reply exists, while real messages to
 * oneself, repeated peer texts and ordinary replies keep arriving. Mixed
 * history for the same body (the line itself was sent this very text inside
 * the window) keeps the arrival: a real self-message is never dropped.
 */
class SipSelfCopyPolicyTest {

    private val now = 1_700_000_000_000L
    private val account = "acc-1"
    private val otherAccount = "acc-2"

    private fun ref(
        accountId: String = account,
        toSelf: Boolean = false,
        body: String = "nonce-marker-77",
        ageMs: Long = 5_000,
    ) = SipSelfCopyPolicy.OutgoingRef(accountId, toSelf, body, now - ageMs)

    private fun gate(
        ledger: List<SipSelfCopyPolicy.OutgoingRef> = emptyList(),
        accountId: String = account,
        body: String = "nonce-marker-77",
        fromUser: String? = "alice",
        fromDomain: String? = "example.invalid",
        ownUser: String? = "alice",
        ownDomain: String? = "example.invalid",
    ) = SipSelfCopyPolicy.isReflectedSelfCopy(
        ledger = ledger,
        accountId = accountId,
        body = body,
        fromUser = fromUser,
        fromDomain = fromDomain,
        ownUser = ownUser,
        ownDomain = ownDomain,
        nowMs = now,
    )

    @Test
    fun reflectedCopyOfOwnOutgoingToPeerIsSuppressed() {
        assertTrue(gate(ledger = listOf(ref())))
    }

    @Test
    fun domainMatchIgnoresCaseButUserMatchIsExact() {
        assertTrue(
            gate(
                ledger = listOf(ref()),
                fromDomain = "EXAMPLE.INVALID",
                ownDomain = "example.invalid",
            )
        )
        assertFalse(gate(ledger = listOf(ref()), fromUser = "Alice", ownUser = "alice"))
        assertFalse(gate(ledger = listOf(ref()), fromUser = "alice", ownUser = "Alice"))
    }

    @Test
    fun absentIdentityNeverMatches() {
        assertFalse(gate(ledger = listOf(ref()), ownDomain = null, fromDomain = null))
        assertFalse(gate(ledger = listOf(ref()), ownDomain = "", fromDomain = ""))
        assertFalse(gate(ledger = listOf(ref()), ownUser = null, fromUser = null))
        assertFalse(gate(ledger = listOf(ref()), ownUser = "", fromUser = ""))
        assertFalse(gate(ledger = listOf(ref()), fromDomain = "", ownDomain = "example.invalid"))
    }

    @Test
    fun realMessageToOneSelfIsKeptEvenWithMixedHistory() {
        // The line itself was sent this very text inside the window: the arrival
        // may be that real self-message, so it is kept even though an older send
        // of the same body to somebody else also sits in the window.
        val mixed = listOf(ref(ageMs = 30_000), ref(toSelf = true, ageMs = 2_000))
        assertFalse(gate(ledger = mixed))
        // Only the self-send, no peer send at all: kept.
        assertFalse(gate(ledger = listOf(ref(toSelf = true))))
        // An aged-out self-send does not shadow a fresh peer send.
        assertTrue(gate(ledger = listOf(ref(toSelf = true, ageMs = 300_000), ref(ageMs = 3_000))))
    }

    @Test
    fun repeatedIdenticalTextsToPeerAreEachSuppressed() {
        val repeated = listOf(ref(body = "same body"), ref(body = "same body", ageMs = 1_000))
        assertTrue(gate(ledger = repeated, body = "same body"))
    }

    @Test
    fun peerReplyAndPeerTextNeverMatch() {
        assertFalse(gate(ledger = listOf(ref()), fromUser = "bob", fromDomain = "example.invalid"))
        assertFalse(gate(ledger = listOf(ref(body = "other")), body = "different"))
        assertFalse(gate(ledger = listOf(ref(accountId = otherAccount))))
    }

    @Test
    fun blankBodyNeverMatches() {
        assertFalse(gate(ledger = listOf(ref()), body = ""))
        assertFalse(gate(ledger = listOf(ref(body = "")), body = ""))
    }

    @Test
    fun distinctImdnFromOwnIdentityNeverMatches() {
        // A distinct IMDN notification (own identity as From, notification body
        // unlike any outgoing text) is kept: only the outgoing body itself is
        // the reflected copy. Regression control per #1449 comment 8114650406.
        assertFalse(gate(ledger = listOf(ref()), body = "imdn-delivered-notice"))
    }

    @Test
    fun oldSendsOutsideTheEchoWindowNeverMatch() {
        assertFalse(gate(ledger = listOf(ref(ageMs = SipSelfCopyPolicy.ECHO_WINDOW_MS + 1))))
        assertTrue(gate(ledger = listOf(ref(ageMs = SipSelfCopyPolicy.ECHO_WINDOW_MS))))
    }

    @Test
    fun reversedLocalUserWithMatchingDomainDoesNotMatch() {
        assertFalse(gate(ledger = listOf(ref()), fromUser = "acila", ownUser = "alice"))
        assertFalse(gate(ledger = listOf(ref()), fromUser = "alice".reversed(), ownUser = "alice"))
    }

    @Test
    fun futureStampedRefsNeverMatchAfterRollback() {
        val future = SipSelfCopyPolicy.OutgoingRef(account, false, "nonce-marker-77", now + 60_000)
        assertFalse(gate(ledger = listOf(future)))
        val futureSelf = SipSelfCopyPolicy.OutgoingRef(account, true, "nonce-marker-77", now + 60_000)
        // Out of window either way: it neither protects a self-message nor shadows the echo.
        assertTrue(gate(ledger = listOf(futureSelf, ref())))
    }
}
