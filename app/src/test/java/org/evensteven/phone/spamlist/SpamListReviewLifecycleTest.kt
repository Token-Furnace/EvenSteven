package org.evensteven.phone.spamlist

import java.io.File
import java.io.IOException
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
 * #958 ATT22 reopen repair: the review approval lifecycle under overlapping
 * refreshes, IO failures mid-dialog, same-body continuity, removal and cancel
 * races, and the true save outcome. All through the real SpamListStore paths,
 * synthetic made-up 555-pattern fixtures only.
 */
class SpamListReviewLifecycleTest {

    @get:Rule val folder = TemporaryFolder()

    private val number = "+12025550143"
    private val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
    private var answer: () -> SpamListResponse = { ok("$number\n+12025550144\n+12025550145\n") }

    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun SpamListStore.hit(number: String?, home: String?) = find(number, home).maxByOrNull { it.block }
    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private fun open(root: File = folder.root) = SpamListStore(root, { answer() }, { 1_000L }).apply { load() }

    private fun holding(root: File = folder.root): Pair<SpamListStore, String> {
        val store = open(root)
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val review = store.pendingReview.value!!
        assertEquals(id, review.listId)
        return store to id
    }

    @Test fun ioFailureMidDialogKeepsHeldReviewConfirmable() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        answer = { throw IOException("network down") }
        store.refresh(id)
        // The failed download changed nothing: the reviewed dialog stays held and actionable.
        assertTrue(store.pendingReview.value === review)
        assertEquals(SpamListError.NETWORK, store.lists.value.single().error)
        assertTrue(store.confirmReview(review))
        assertNull(store.pendingReview.value)
        assertNull(store.lists.value.single().error)
        assertEquals(1, store.lists.value.single().count)
        assertNotNull(store.hit("+12025550199", "1"))
    }

    @Test fun scheduledSameBodyWhileManualReviewOpenKeepsReviewAndItsDiff() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        val body = "+12025550199\n"
        answer = { ok(body) }
        store.refresh(id) // scheduled, unattended, same download already held for review
        assertTrue(store.pendingReview.value === review)
        assertEquals(sha256(body), review.contentHash)
        // The reviewed diff is preserved: acceptance still installs exactly it.
        assertTrue(store.confirmReview(review))
        assertEquals(1, store.lists.value.single().count)
        assertNotNull(store.hit("+12025550199", "1"))
    }

    @Test fun scheduledSameBodyManualReheldKeepsOriginalInstanceConfirmable() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        assertTrue(store.pendingReview.value === review)
        assertTrue(store.confirmReview(review))
    }

    @Test fun scheduledDifferentBodyWhileManualReviewOpenInvalidatesNeverAuthorizes() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        answer = { ok("+12025550198\n") }
        store.refresh(id)
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(review))
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertNull(store.hit("+12025550199", "1"))
        assertNull(store.hit("+12025550198", "1"))
        assertEquals(3, store.lists.value.single().count)
    }

    @Test fun removeWhileReviewOpenDismissesPromptCleanly() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        store.remove(id)
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(review))
        assertTrue(store.lists.value.isEmpty())
        assertNull(store.hit(number, null))
        assertNull(store.hit("+12025550199", "1"))
    }

    @Test fun cancelDismissesPromptAndKeepsNoticeState() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        store.dismissReview()
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(review))
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals(3, store.lists.value.single().count)
        assertNull(store.hit("+12025550199", "1"))
    }

    @Test fun saveFailureAcceptReturnsFalseRetryNoSilentSuccess() {
        val root = folder.root
        val (store, id) = holding(root)
        val review = store.pendingReview.value!!
        assertTrue(File(root, "$id.txt").delete())
        assertTrue(File(root, "$id.txt").mkdir())
        assertFalse(store.confirmReview(review))
        // Nothing was installed and no success was claimed: the review stays held for a retry.
        assertTrue(store.pendingReview.value === review)
        assertEquals(3, store.lists.value.single().count)
        assertEquals(SpamListError.SAVE_FAILED, store.lists.value.single().error)
        assertNull(store.hit("+12025550199", "1"))
        assertTrue(File(root, "$id.txt").delete())
        assertTrue(store.confirmReview(review))
        assertNull(store.pendingReview.value)
        assertEquals(1, store.lists.value.single().count)
        assertNotNull(store.hit("+12025550199", "1"))
    }

    @Test fun overlapTwoFailuresLateSupersededHeldConfirmable() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        val gate = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        answer = {
            entered.countDown()
            gate.await()
            ok("$number\n+12025550146\n+12025550147\n")
        }
        val late = Thread { store.refresh(id) }
        late.start()
        entered.await()
        answer = { throw IOException("down") }
        store.refresh(id)
        store.refresh(id)
        gate.countDown()
        late.join()
        // Both failures and the late success were superseded or no-ops: nothing of
        // the late download became current, the held review stays confirmable.
        assertEquals(3, store.lists.value.single().count)
        assertEquals(SpamListError.NETWORK, store.lists.value.single().error)
        assertTrue(store.pendingReview.value === review)
        assertTrue(store.confirmReview(review))
        assertNull(store.hit("+12025550146", "1"))
        assertNotNull(store.hit("+12025550199", "1"))
    }

    @Test fun lateSuccessAfterFailureNeverBecomesCurrent() {
        val root = folder.root
        val store = open(root)
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val review = store.pendingReview.value!!
        val gate = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.CountDownLatch(1)
        answer = {
            released.countDown()
            gate.await()
            ok("$number\n+12025550146\n+12025550147\n")
        }
        val late = Thread { store.refresh(id) }
        late.start()
        released.await()
        // The newer refresh fails first; the late one succeeds afterwards.
        answer = { throw IOException("down") }
        store.refresh(id)
        gate.countDown()
        late.join()
        // The late success was superseded: nothing of it became current, the review stays confirmable.
        assertEquals(3, store.lists.value.single().count)
        assertTrue(store.pendingReview.value === review)
        assertTrue(store.confirmReview(review))
        assertNull(store.hit("+12025550146", "1"))
    }

    @Test fun cancelRaceDuringScheduledRefreshLeavesNoDeadPrompt() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        val gate = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        answer = {
            entered.countDown()
            gate.await()
            ok("+12025550199\n")
        }
        val scheduled = Thread { store.refresh(id) }
        scheduled.start()
        entered.await()
        // The user cancels while the scheduled refresh is in flight.
        store.dismissReview()
        gate.countDown()
        scheduled.join()
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(review))
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals(3, store.lists.value.single().count)
        assertNull(store.hit("+12025550199", "1"))
    }

    @Test fun successThenFailureKeepsCurrentTurnAndInvalidatesHeldReview() {
        val (store, id) = holding()
        val review = store.pendingReview.value!!
        answer = { ok("$number\n+12025550146\n+12025550147\n") }
        store.refresh(id)
        assertNull(store.pendingReview.value)
        assertFalse(store.confirmReview(review))
        assertEquals(3, store.lists.value.single().count)
        answer = { throw IOException("down") }
        store.refresh(id)
        assertEquals(SpamListError.NETWORK, store.lists.value.single().error)
        assertEquals(3, store.lists.value.single().count)
    }
}
