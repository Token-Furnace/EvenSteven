package org.evensteven.phone.spamlist

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #958 ATTEST22 reviewed acceptance for a guarded refresh: a manual update must
 * not ride past the shrink/growth guard by userAsked alone. An anomalous
 * shrink or growth keeps the last good copy and notifies, exactly as an
 * unattended refresh; what a manual refresh adds is THIS download held for
 * review, and only the user's explicit acceptance of this very download
 * installs it. Synthetic made-up 555-pattern fixtures only, through the real
 * SpamListStore paths.
 */
class SpamListReviewTest {

    @get:Rule val folder = TemporaryFolder()

    private val number = "+12025550143"
    private val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
    private var answer: () -> SpamListResponse = { ok("$number\n+12025550144\n+12025550145\n") }

    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun SpamListStore.hit(number: String?, home: String?) = find(number, home).maxByOrNull { it.block }
    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private fun open(root: File = folder.root) = SpamListStore(root, { answer() }, { 1_000L }).apply { load() }

    @Test fun manualShrinkKeepsLastGoodNotifiesAndHoldsThisDownloadForReview() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        val body = "+12025550199\n"
        answer = { ok(body) }
        store.refresh(id, userAsked = true)
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
        val review = store.pendingReview.value
        assertNotNull(review)
        assertEquals(id, review?.listId)
        assertEquals(3, review?.beforeCount)
        assertEquals(1, review?.snapshot?.size)
        assertEquals(SpamListError.SHRANK, review?.tripped)
        assertEquals(sha256(body), review?.contentHash)
        // Nothing installed yet: no partial apply, the old copy still matches.
        assertNull(store.hit("+12025550199", "1"))
        assertEquals(3, store.lists.value.single().count)
    }

    @Test fun shrinkScheduledHasTheSameProtectionAndHoldsNothingForReview() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id)
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
        assertNull(store.pendingReview.value)
        assertNull(store.hit("+12025550199", "1"))
    }

    @Test fun manualGrowthKeepsLastGoodNotifiedAndHoldsTheDownloadLikewise() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        val many = (200..1204).joinToString("\n") { "+1202555%04d".format(it) }
        answer = { ok(many) }
        store.refresh(id, userAsked = true)
        assertEquals(SpamListError.GREW, store.lists.value.single().error)
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
        val review = store.pendingReview.value
        assertNotNull(review)
        assertEquals(SpamListError.GREW, review?.tripped)
        assertNull(store.hit("+12025550200", "1"))
    }

    @Test fun intentionalAcceptOfReviewedShrinkAppliesExactlyThatChange() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val review = store.pendingReview.value!!
        assertTrue(store.confirmReview(review))
        assertNull(store.pendingReview.value)
        assertNull(store.lists.value.single().error)
        assertEquals(1, store.lists.value.single().count)
        assertEquals(review.snapshot.coveredCount, store.lists.value.single().coveredCount)
        assertNull(store.hit(number, null))
        assertNotNull(store.hit("+12025550199", "1"))
        // Exactly that change survives a reload: the copy holds the reviewed rows only.
        val reopened = open()
        assertEquals(1, reopened.lists.value.single().count)
        assertNull(reopened.hit(number, null))
        assertNotNull(reopened.hit("+12025550199", "1"))
    }

    @Test fun dismissOfReviewedChangeInstallsNothingAndKeepsTheNotice() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        store.dismissReview()
        assertNull(store.pendingReview.value)
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
        assertEquals(3, store.lists.value.single().count)
        assertNull(store.hit("+12025550199", "1"))
    }

    @Test fun aStaleWarningFromAnotherDownloadCannotAuthorize() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val first = store.pendingReview.value!!
        // Before the accept another download arrived: a different shrink.
        answer = { ok("+12025550198\n") }
        store.refresh(id, userAsked = true)
        val second = store.pendingReview.value
        assertFalse(store.confirmReview(first))
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
        assertNull(store.hit("+12025550199", "1"))
        assertNull(store.hit("+12025550198", "1"))
        assertTrue(store.confirmReview(second!!))
        assertNull(store.hit("+12025550199", "1"))
        assertNotNull(store.hit("+12025550198", "1"))
    }

    @Test fun anUnattendedRefreshOvertakingTheReviewLeavesTheWarningStale() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val first = store.pendingReview.value!!
        answer = { ok("+12025550198\n") }
        store.refresh(id)
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(first))
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
    }

    @Test fun aValidDownloadOvertakingTheReviewLeavesTheWarningStale() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val first = store.pendingReview.value!!
        // A normal valid download for the same list overtakes the held review.
        answer = { ok("$number\n+12025550146\n+12025550147\n") }
        store.refresh(id, userAsked = true)
        assertNull(store.lists.value.single().error)
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(first))
        assertEquals(3, store.lists.value.single().count)
        assertNotNull(store.hit(number, null))
    }

    @Test fun normalValidManualUpdateAppliesSilentlyWithNoSpuriousReview() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("$number\n+12025550146\n") }
        store.refresh(id, userAsked = true)
        assertNull(store.lists.value.single().error)
        assertNull(store.pendingReview.value)
        assertEquals(2, store.lists.value.single().count)
        assertNotNull(store.hit("+12025550146", "1"))
    }
}
