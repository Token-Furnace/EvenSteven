package org.evensteven.phone.spamlist

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpamListStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val number = "+12025550143"
    private val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
    private var asked: SubscribedSpamList? = null
    private var answer: () -> SpamListResponse = { ok("$number\n+12025550144\n+12025550145\n") }
    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun open() = SpamListStore(folder.root, { asked = it; answer() }, { 1_000L }).apply { load() }

    @Test fun nothingIsDownloadedUntilAListIsAddedAndAcceptanceIsKept() {
        val store = open()
        store.refreshAll()
        assertNull(asked)
        store.add(offer)
        val saved = open().lists.value.single()
        assertEquals(1_000L, saved.termsAcceptedMs)
        assertEquals("https://example.org/", saved.offer.termsUrl)
    }

    @Test fun warnsByDefaultBlocksOnlyWhenAskedAndSurvivesARestart() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        assertEquals(SpamListHit("Mine", block = false), store.find("2025550143", "1"))
        store.setBlock(id, true)
        assertEquals(SpamListHit("Mine", block = true), open().find(number, null))
        assertNull(store.find("+12025550199", "1"))
    }

    @Test fun badDownloadsKeepTheLastGoodCopy() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        // Over 1,000 more rows than the 3 installed ones, none of them those 3.
        val many = (200..1204).joinToString("\n") { "+1202555%04d".format(it) }
        val bad = mapOf<SpamListError, () -> SpamListResponse>(
            SpamListError.NETWORK to { throw IOException() },
            SpamListError.TOO_LARGE to { throw TooLargeException() },
            SpamListError.SERVER to { SpamListResponse(404, null, null, null) },
            SpamListError.NOT_A_LIST to { ok("<html>sign in</html>") },
            SpamListError.INCOMPLETE to { ok("[\"$number\",") },
            SpamListError.SHRANK to { ok("+12025550199\n") },
            SpamListError.GREW to { ok(many) },
        )
        for ((error, response) in bad) {
            answer = response
            store.refresh(id)
            assertEquals(error, store.lists.value.single().error)
            assertEquals("Mine", store.find(number, null)?.listName)
        }
        // A refresh the user asked for accepts even a big growth.
        store.refresh(id, userAsked = true)
        assertNull(store.find(number, null))
        assertNull(store.lists.value.single().error)
    }

    @Test fun unreadableCopyIsDownloadedAgainInFull() {
        val id = open().run { add(offer)!!.id.also { refresh(it) } }
        answer = {
            if (asked?.etag != null) SpamListResponse(304, null, null, null)
            else ok("$number\n+12025550144\n+12025550146\n")
        }
        for (damage in listOf<(java.io.File) -> Unit>({ it.delete() }, { it.writeText("broken") })) {
            damage(folder.root.resolve("$id.txt"))
            val store = open()
            assertNull(store.find(number, null))
            store.refresh(id)
            assertNull(store.lists.value.single().error)
            assertEquals("Mine", store.find(number, null)?.listName)
        }
    }

    @Test(timeout = 20_000) fun endlessDownloadIsGivenUpAndTheNextOneWorks() {
        val stopped = java.util.concurrent.CountDownLatch(1)
        val drip = object : java.io.InputStream() {
            override fun read() = '1'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                runCatching { Thread.sleep(20) }.onFailure { Thread.currentThread().interrupt() }
                b[off] = '1'.code.toByte()
                return 1
            }
        }
        val store = SpamListStore(folder.root, { answer() }, { 1_000L }, downloadLimitMs = 1_000).apply { load() }
        answer = {
            try {
                SpamListResponse(200, SpamListStore.readCapped(drip), null, null)
            } finally {
                stopped.countDown()
            }
        }
        assertEquals(AddOutcome.Refused(SpamListError.NETWORK), store.beginAdd(offer))
        assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
        answer = { ok("$number\n") }
        assertTrue(store.beginAdd(offer) is AddOutcome.Installed)
    }

    @Test fun wideRangesOutsidePlusOneTriggerTheGrewGuard() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("$number\n+12025550144\n+12025550145\n+57300*\n+57301*\n") }
        store.refresh(id)
        assertEquals(SpamListError.GREW, store.lists.value.single().error)
        assertNull(store.find("+573001234567", null))
    }

    @Test fun oneWideRangeCountsAsManyRowsForTheGrewGuard() {
        // 7-digit +1 range = 10,000 numbers; row count alone would hide it.
        val store = open()
        answer = { ok("+12025550143\n") }
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+1202555*\n") }
        store.refresh(id)
        assertEquals(SpamListError.GREW, store.lists.value.single().error)
        assertEquals("Mine", store.find(number, null)?.listName)
        store.refresh(id, userAsked = true)
        assertNull(store.lists.value.single().error)
        assertEquals(1, store.lists.value.single().count)
    }

    @Test fun unchangedListIsAskedForByTagAndKept() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { SpamListResponse(304, null, null, null) }
        store.refresh(id)
        assertEquals("\"v1\"", asked?.etag)
        assertEquals("\"v1\"", store.lists.value.single().etag)
        assertEquals("Mine", store.find(number, null)?.listName)
    }

    @Test fun removingDeletesTheCopy() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        store.remove(id)
        assertNull(store.find(number, null))
        assertEquals(listOf("lists.json"), folder.root.list()!!.toList())
    }

    @Test fun addressJavaCannotOpenIsAFailedDownload() {
        val store = open()
        val id = store.add(offer)!!.id
        answer = { throw IllegalArgumentException("port out of range:99999") }
        store.refresh(id)
        assertEquals(SpamListError.NETWORK, store.lists.value.single().error)
    }

    @Test fun addingBeforeLoadKeepsTheSavedLists() {
        open().add(offer)
        val early = SpamListStore(folder.root, { answer() }, { 1_000L })
        early.add(offer.copy(url = "https://example.org/b.txt"))
        assertEquals(2, open().lists.value.size)
    }

    @Test fun refusalSaysWhyNothingWasAdded() {
        val store = open()
        assertNull(SpamListStore.refusal(store.lists.value, offer))
        store.add(offer)
        assertNull(store.add(offer))
        assertEquals(SpamListRefusal.DUPLICATE, SpamListStore.refusal(store.lists.value, offer))
        repeat(SpamListStore.MAX_LISTS - 1) { store.add(offer.copy(url = "https://example.org/$it")) }
        val another = offer.copy(url = "https://example.org/more")
        assertNull(store.add(another))
        assertEquals(SpamListRefusal.FULL, SpamListStore.refusal(store.lists.value, another))
    }

    @Test fun rangesAreCountedForTheSettingsNote() {
        val store = open()
        answer = { ok("+57300*\n") }
        store.beginAdd(offer)
        val list = open().lists.value.single()
        assertEquals(1, list.count)
        assertEquals(10_000_000L, list.coveredCount)
    }

    @Test fun lostCopyStillGuardsAgainstAWideRangeAndSaysItMatchesNobody() {
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        folder.root.resolve("$id.txt").delete()
        val reopened = open()
        assertEquals(false, reopened.lists.value.single().hasCopy)
        answer = { ok("$number\n+1416555*\n") }
        reopened.refreshMissing()
        assertEquals(SpamListError.GREW, reopened.lists.value.single().error)
        assertEquals(false, reopened.lists.value.single().hasCopy)
        assertNull(reopened.find(number, null))
        reopened.refresh(id, userAsked = true)
        assertTrue(reopened.lists.value.single().hasCopy)
    }

    @Test fun onlyListsWithoutACopyAreDownloadedAfterLoading() {
        val store = open()
        store.beginAdd(offer)
        asked = null
        open().refreshMissing()
        assertNull(asked)
    }

    private val suggested = SpamListCatalog.offers.first()
    private fun elsewhere() =
        SpamListStore(folder.newFolder(), { asked = it; answer() }, { 2_000L }).apply { load() }

    /** A store with one suggested list that blocks and one typed list. */
    private fun twoLists() = open().apply {
        answer = { ok("$number\n") }
        setBlock((beginAdd(suggested) as AddOutcome.Installed).list.id, true)
        beginAdd(offer)
    }

    @Test fun backupCarriesChoicesNotNumbersAndTypedAddressesOnlyWhenProtected() {
        val store = twoLists()
        val plain = store.exportBackup(includePrivate = false).toString()
        assertTrue("example.org" !in plain)
        val full = store.exportBackup(includePrivate = true)
        assertTrue("example.org" in full.toString())
        assertTrue(number.drop(1) !in full.toString())

        val other = elsewhere()
        assertTrue(other.restoreBackup(full, withPrivate = true))
        assertEquals(listOf(suggested.url, offer.url), other.lists.value.map { it.offer.url })
        assertEquals(listOf(true, false), other.lists.value.map { it.block })
        assertEquals(listOf(false, false), other.lists.value.map { it.hasCopy })
        assertNull(other.find(number, null))
        other.refreshMissing()
        assertEquals(true, other.find(number, null)?.block)
        assertTrue(other.lists.value.all { it.hasCopy && it.error == null })
    }

    @Test fun plainBackupBringsNoTypedAddressAndKeepsTheOnesOnThisPhone() {
        val full = twoLists().exportBackup(includePrivate = true)
        val other = elsewhere()
        val own = offer.copy(url = "https://example.org/own.txt")
        other.add(own)
        assertTrue(other.restoreBackup(full, withPrivate = false))
        assertEquals(listOf(suggested.url, own.url), other.lists.value.map { it.offer.url })
    }

    @Test fun fullPlainRestoreNeverDropsATypedList() {
        val backup = twoLists().exportBackup(includePrivate = false)
        val other = elsewhere()
        repeat(SpamListStore.MAX_LISTS) { other.add(offer.copy(url = "https://example.org/$it")) }
        val own = other.lists.value.map { it.offer.url }
        assertTrue(other.restoreBackup(backup, withPrivate = false))
        assertEquals(own, other.lists.value.map { it.offer.url })
    }

    @Test fun undoneRestoreBringsListsAndCopiesBack() {
        val store = twoLists()
        val undo = store.checkpoint()
        store.restoreBackup(org.json.JSONArray(), withPrivate = true)
        assertNull(store.find(number, null))
        undo()
        assertEquals(2, open().lists.value.size)
        assertEquals(true, open().find(number, null)?.block)
    }

    @Test fun addressesAreCheckedAndGitHubPagesBecomeFiles() {
        val page = SpamListCatalog.fromAddress("https://github.com/o/r/blob/main/d/l.txt", "1")!!
        assertEquals("https://raw.githubusercontent.com/o/r/main/d/l.txt", page.url)
        assertEquals("https://github.com/o/r", page.termsUrl)
        for (bad in listOf("http://example.org/a", "https://u:p@example.org/a", "file:///a", "hello", "")) {
            assertNull(bad, SpamListCatalog.fromAddress(bad, "1"))
        }
        assertTrue(SpamListCatalog.offers.all { it.url.startsWith("https://") && it.termsUrl.startsWith("https://") })
    }
}
