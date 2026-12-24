package org.evensteven.phone.spamlist

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #958 repair / ES958-ROOM-2135: corrupted refresh fallback across restart.
 *
 * A corrupt index used to load as empty and the next save() then overwrote the only copy
 * of every saved subscription. The repair preserves the bytes first (lists.json.corrupt)
 * and a corrupt/degraded load fails closed for the lookup without resurrecting orphaned
 * copy files. This test pins that behaviour through the real SpamListStore paths, with a
 * store reopen simulating a restart.
 *
 * NOTE: not run here (no Gradle/android.jar on this container); ready to apply to
 * /scratch/candidate/app/src/test/java/org/evensteven/phone/spamlist/.
 */
class SpamListCorruptIndexRestartFallbackTest {

    @get:Rule val folder = TemporaryFolder()

    private val number = "+12025550143"
    private val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1", scopeCountries = setOf("US"))
    private var answer: () -> SpamListResponse = { ok("$number\n+12025550144\n+12025550145\n") }
    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun open(root: File = folder.root) = SpamListStore(root, { answer() }, { 1_000L }).apply { load() }

    /** Installs one healthy list with a copy on disk and refreshes it once. */
    private fun install(root: File): Pair<SpamListStore, String> {
        val store = open(root)
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        store.refresh(id)
        assertNull(store.lists.value.single().error)
        assertTrue(store.find(number, null).isNotEmpty())
        return store to id
    }

    @Test
    fun corruptIndexAcrossRestartPreservesBytesFailsClosedAndDoesNotResurrectCopies() {
        val root = folder.root
        val (store, id) = install(root)
        val copy = File(root, "$id.txt")
        assertTrue(copy.exists())
        val copyBytes = copy.readBytes()

        // Corrupt the index (torn save / crash mid-write).
        File(root, "lists.json").writeText("{ not valid json at all }")

        // Restart: a brand-new store on the same directory.
        val restarted = open(root)

        // The corrupt bytes are preserved beside the index for recovery.
        val corrupt = File(root, "lists.json.corrupt")
        assertTrue(corrupt.exists())
        assertTrue(corrupt.readBytes().contentEquals("{ not valid json at all }".toByteArray()))

        // Fail closed: no subscriptions surface, the lookup is closed, and the orphaned
        // copy file is not resurrected just because its bytes are still on disk.
        assertTrue(restarted.lists.value.isEmpty())
        assertEquals(SpamListStore.Health.DEGRADED, restarted.health())
        assertNull(restarted.lookupHits(number, null))
        assertTrue(restarted.find(number, null).isEmpty())
        assertTrue(restarted.find("+12025550144", null).isEmpty())
        // The copy file itself is left untouched (not trusted, not deleted).
        assertTrue(copy.exists())
        assertArrayEquals(copyBytes, copy.readBytes())

        // A healthy rewrite of the index recovers the store to READY (empty: list metadata
        // was lost with the corrupt index, subscriptions must be re-added/recovered).
        File(root, "lists.json").writeText("[]")
        val repaired = open(root)
        assertEquals(SpamListStore.Health.READY, repaired.health())
        assertTrue(repaired.lists.value.isEmpty())
        assertEquals(emptyList<SubscribedSpamList>(), repaired.lookupHits(number, null))
    }

    @Test
    fun manualShrinkKeepsLastGoodAndErrorAcrossRestart() {
        val root = folder.root
        val (store, id) = install(root)
        val copy = File(root, "$id.txt")
        val before = copy.readBytes()

        // Manual refresh with a shrinking download: the guard trips, last good is kept,
        // the row is notified and the download is held for review.
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals(3, store.lists.value.single().count)
        assertArrayEquals(before, copy.readBytes())
        assertNotNull(store.pendingReview.value)

        // Restart: the persisted error and last-good copy survive; the in-memory held
        // review does not (pendingReview is not persisted to the index).
        val restarted = open(root)
        val re = restarted.lists.value.single()
        assertEquals(SpamListError.SHRANK, re.error)
        assertEquals(3, re.count)
        assertArrayEquals(before, File(root, "$id.txt").readBytes())
        assertTrue(restarted.find(number, null).isNotEmpty())
        assertNull(restarted.pendingReview.value)
    }
}
