package org.evensteven.phone.spamlist

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.ScreeningActions
import java.io.IOException
import org.evensteven.phone.data.backup.BackupException
import org.evensteven.phone.data.backup.BackupFailure
import org.evensteven.phone.data.backup.SpamRestoreResult
import org.evensteven.phone.data.backup.spamListsPart
import org.evensteven.phone.data.backup.spamRestoreResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    private fun SpamListStore.hit(number: String?, home: String?) = find(number, home).maxByOrNull { it.block }
    private fun open(root: java.io.File = folder.root) = SpamListStore(root, { asked = it; answer() }, { 1_000L }).apply { load() }

    @Test fun nothingIsDownloadedUntilAListIsAddedAndAcceptanceIsKept() {
        val store = open()
        store.refreshAll()
        assertNull(asked)
        store.add(offer)
        val saved = open().lists.value.single()
        assertEquals(1_000L, saved.termsAcceptedMs)
        assertEquals("https://example.org/", saved.offer.termsUrl)
    }

    @Test fun reloadWhileReadyKeepsTheMatch() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        assertEquals(false, store.hit(number, null)?.block)
        store.load()
        assertEquals(false, store.hit(number, null)?.block)
        assertNotNull(store.hit(number, null))
    }

    @Test fun warnsByDefaultBlocksOnlyWhenAskedAndSurvivesARestart() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        assertEquals(false, store.hit("2025550143", "1")?.block)
        store.setBlock(id, true)
        assertEquals(true, open().hit(number, null)?.block)
        assertNull(store.hit("+12025550199", "1"))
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
            assertEquals("Mine", store.hit(number, null)?.offer?.name)
        }
        // A refresh the user asked for accepts even a big growth.
        store.refresh(id, userAsked = true)
        assertNull(store.hit(number, null))
        assertNull(store.lists.value.single().error)
    }

    @Test fun firstUpdateNowOnlyWarnsAboutAShrunkenList() {
        val store = open()
        val full = (100..199).joinToString("") { "+12025550$it\n" }
        answer = { ok(full) }
        val id = store.add(offer)!!.id
        store.refresh(id)
        answer = { ok("+12025550100\n") }
        store.refresh(id, userAsked = true)
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        assertEquals(100, store.lists.value.single().count)
        // The warning says "Update now to accept it": the second request does.
        store.refresh(id, userAsked = true)
        assertNull(store.lists.value.single().error)
        assertEquals(1, store.lists.value.single().count)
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
            assertNull(store.hit(number, null))
            store.refresh(id)
            assertNull(store.lists.value.single().error)
            assertEquals("Mine", store.hit(number, null)?.offer?.name)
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
        assertNull(store.hit("+573001234567", null))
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
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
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
        assertEquals("Mine", store.hit(number, null)?.offer?.name)
    }

    @Test fun removingDeletesTheCopy() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        store.remove(id)
        assertNull(store.hit(number, null))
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
        assertNull(reopened.hit(number, null))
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
    private fun twoLists(root: java.io.File = folder.root) = open(root).apply {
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
        assertNull(other.hit(number, null))
        other.refreshMissing()
        assertEquals(true, other.hit(number, null)?.block)
        assertTrue(other.lists.value.all { it.hasCopy && it.error == null })
    }

    @Test fun retiredPrivateBackupKeepsAllowlistedScopeAcrossReloadAndRefresh() {
        // The synthetic number must be valid under the strict validator for its
        // country: +56912345678 starts with 91, which the in-tree CL metadata
        // rejects, so the fixture uses a valid Chilean number instead.
        val retired = listOf(
            "https://raw.githubusercontent.com/jhonsu01/OpenCallShield/main/spam_numbers.json" to ("57" to "+573001234567"),
            "https://raw.githubusercontent.com/racuna/SpamChile/main/ChileSpam.csv" to ("56" to "+56961234567"),
        )
        for ((url, countryAndNumber) in retired) {
            val (country, allowed) = countryAndNumber
            answer = { ok("$allowed\n+12025550143\n") }
            val source = open(folder.newFolder())
            val typed = SpamListCatalog.fromAddress(url, country)!!
            val installed = source.add(typed)!!
            source.setBlock(installed.id, true)
            val backup = source.exportBackup(includePrivate = true)
            assertTrue("backup should carry declared scope", backup.getJSONObject(0).has("scopeCountries"))
            backup.getJSONObject(0).put("scopeCountries", "US,CO,CL") // untrusted and intentionally wider

            val destinationRoot = folder.newFolder()
            val destination = open(destinationRoot)
            assertTrue(destination.restoreBackup(backup, withPrivate = true))
            destination.refreshMissing()
            val loaded = open(destinationRoot)
            assertEquals(setOf(if (country == "57") "CO" else "CL"), loaded.lists.value.single().scopeCountries)
            assertTrue(loaded.lists.value.single().block)
            assertNotNull("$country ${loaded.lists.value.single()}", loaded.hit(allowed, null))
            assertNull("foreign number must not pass scope", loaded.hit("+12025550143", null))
            // Consent is carried, not silently re-accepted, and no second list
            // appears for the foreign row.
            assertEquals("consent is carried", 1_000L, loaded.lists.value.single().termsAcceptedMs)
            assertEquals(1, loaded.lists.value.size)
            // Refresh and reload keep the enforced scope and both controls.
            loaded.refresh(loaded.lists.value.single().id)
            assertNotNull("allowed must still match after refresh", loaded.hit(allowed, null))
            assertNull("foreign must still not match after refresh", loaded.hit("+12025550143", null))
            val reloaded = open(destinationRoot)
            assertEquals(setOf(if (country == "57") "CO" else "CL"), reloaded.lists.value.single().scopeCountries)
            assertNotNull("allowed must still match after reload", reloaded.hit(allowed, null))
            assertNull("foreign must still not match after reload", reloaded.hit("+12025550143", null))
        }
    }

    @Test fun retiredLegacyEmptyScopeFallsBackToCatalogScope() {
        val url = "https://raw.githubusercontent.com/racuna/SpamChile/main/ChileSpam.csv"
        val allowed = "+56961234567"
        val foreign = "+12025550143"
        answer = { ok("$allowed\n$foreign\n") }
        val source = open(folder.newFolder())
        val typed = SpamListCatalog.fromAddress(url, "56")!!
        val installed = source.add(typed)!!
        source.setBlock(installed.id, true)
        // An old backup may have no scope key at all; the retired URL must still
        // restore its reviewed scope, not an empty or wider one.
        val backup = source.exportBackup(includePrivate = true)
        backup.getJSONObject(0).remove("scopeCountries")

        val destinationRoot = folder.newFolder()
        val destination = open(destinationRoot)
        assertTrue(destination.restoreBackup(backup, withPrivate = true))
        destination.refreshMissing()
        val loaded = open(destinationRoot)
        assertEquals(setOf("CL"), loaded.lists.value.single().scopeCountries)
        assertTrue(loaded.lists.value.single().block)
        assertNotNull("allowed number must still match", loaded.hit(allowed, null))
        assertNull("foreign number must not pass scope", loaded.hit(foreign, null))

        // An index saved by an affected build can hold scopeCountries as an
        // empty string instead of missing the key: it must still resolve to
        // the catalog scope, not to "nothing is scoped".
        val legacyIndex = org.json.JSONArray(destinationRoot.resolve("lists.json").readText())
        legacyIndex.getJSONObject(0).put("scopeCountries", "")
        destinationRoot.resolve("lists.json").writeText(legacyIndex.toString())
        val emptyScope = open(destinationRoot)
        assertEquals("empty scope string falls back to catalog scope", setOf("CL"), emptyScope.lists.value.single().scopeCountries)
        assertNotNull("allowed number still matches", emptyScope.hit(allowed, null))
        assertNull("foreign number still not matched", emptyScope.hit(foreign, null))
        // The user's own REJECT choice stays theirs; the foreign row is not added
        // to the list and never matches, and no extra list appears.
        assertEquals("user choice kept", CallAction.REJECT, emptyScope.lists.value.single().actions[ScreeningActions.ALL_LINES])
        assertEquals(1, emptyScope.lists.value.size)
    }

    @Test fun retiredPreScopeCopyNeverMatchesForeign() {
        val url = "https://raw.githubusercontent.com/racuna/SpamChile/main/ChileSpam.csv"
        val allowed = "+56961234567"
        val foreign = "+12025550143"
        answer = { ok("$allowed\n$foreign\n") }
        val source = open(folder.newFolder())
        val typed = SpamListCatalog.fromAddress(url, "56")!!
        val installed = source.add(typed)!!
        source.setBlock(installed.id, true)
        val backup = source.exportBackup(includePrivate = true)
        backup.getJSONObject(0).put("scopeCountries", "US,CO,CL") // untrusted and intentionally wider

        val destinationRoot = folder.newFolder()
        val destination = open(destinationRoot)
        assertTrue(destination.restoreBackup(backup, withPrivate = true))
        destination.refreshMissing()
        val loaded = open(destinationRoot)
        // The backup's wider scope must not reach the restored list.
        assertEquals(setOf("CL"), loaded.lists.value.single().scopeCountries)
        assertTrue(loaded.lists.value.single().block)
        assertNotNull("allowed number must still match", loaded.hit(allowed, null))
        assertNull("foreign number must not pass scope", loaded.hit(foreign, null))

        // Simulate a copy saved before scope validation: it still holds a foreign
        // row, and the index keeps the enforced CL scope. The lookup must re-check.
        val id = loaded.lists.value.single().id
        destinationRoot.resolve("$id.txt").writeText("$allowed\n$foreign\n")
        val poisoned = open(destinationRoot)
        assertEquals(setOf("CL"), poisoned.lists.value.single().scopeCountries)
        assertTrue(poisoned.lists.value.single().block)
        assertNotNull("allowed number must still match", poisoned.hit(allowed, null))
        assertNull("a pre-scope copy must not leak a foreign number", poisoned.hit(foreign, null))
    }

    @Test fun retiredBackupWiderScopeIsNotTrusted() {
        val url = "https://raw.githubusercontent.com/jhonsu01/OpenCallShield/main/spam_numbers.json"
        val allowed = "+573001234567"
        val foreign = "+12025550143"
        answer = { ok("$allowed\n$foreign\n") }
        val source = open(folder.newFolder())
        val installed = source.add(SpamListCatalog.fromAddress(url, "57")!!)!!
        source.setBlock(installed.id, true)
        val backup = source.exportBackup(includePrivate = true)
        backup.getJSONObject(0).put("scopeCountries", "US,CL") // wider than the reviewed CO scope
        val destinationRoot = folder.newFolder()
        val destination = open(destinationRoot)
        assertTrue(destination.restoreBackup(backup, withPrivate = true))
        destination.refreshMissing()
        val loaded = open(destinationRoot)
        assertEquals(setOf("CO"), loaded.lists.value.single().scopeCountries)
        assertNotNull("allowed number must still match", loaded.hit(allowed, null))
        assertNull("foreign number must not pass scope", loaded.hit(foreign, null))
    }

    @Test fun restoreWithoutATermsAcceptanceAddsAndDownloadsNothing() {
        val saved = twoLists().exportBackup(includePrivate = true).toString()
        for (accepted in listOf(null, 0, -1, "yes")) {
            val backup = org.json.JSONArray(saved)
            for (i in 0 until backup.length()) backup.getJSONObject(i).apply {
                remove("termsAcceptedMs")
                putOpt("termsAcceptedMs", accepted)
            }
            var downloads = 0
            val other = SpamListStore(folder.newFolder(), { downloads++; answer() }, { 1_000L })
            assertTrue(other.restoreBackup(backup, withPrivate = true))
            other.refreshMissing()
            other.refreshAll()
            assertTrue("$accepted", other.lists.value.isEmpty())
            assertEquals("$accepted", 0, downloads)
        }
    }

    @Test fun restoreWithoutATermsAcceptanceKeepsThisPhonesOwn() {
        val store = twoLists()
        val backup = store.exportBackup(includePrivate = true)
        for (i in 0 until backup.length()) backup.getJSONObject(i).remove("termsAcceptedMs")
        val before = store.lists.value.map { it.termsAcceptedMs }
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        assertEquals(before, store.lists.value.map { it.termsAcceptedMs })
        assertTrue(before.all { it > 0 })
    }

    @Test fun aSavedListWithoutATermsAcceptanceIsNeverDownloaded() {
        twoLists()
        val index = folder.root.resolve("lists.json")
        val saved = org.json.JSONArray(index.readText())
        for (i in 0 until saved.length()) saved.getJSONObject(i).put("termsAcceptedMs", 0)
        index.writeText(saved.toString())
        var downloads = 0
        val store = SpamListStore(folder.root, { downloads++; answer() }, { 1_000L })
        store.load()
        store.refreshAll()
        store.lists.value.forEach { store.refresh(it.id, userAsked = true) }
        assertEquals(0, downloads)
    }

    @Test fun plainBackupBringsNoTypedAddressAndKeepsTheOnesOnThisPhone() {
        val full = twoLists().exportBackup(includePrivate = true)
        val other = elsewhere()
        val own = offer.copy(url = "https://example.org/own.txt")
        other.add(own)
        assertTrue(other.restoreBackup(full, withPrivate = false))
        assertEquals(listOf(suggested.url, own.url), other.lists.value.map { it.offer.url })
    }

    @Test fun aListSwitchedOffForASimIsNotSwitchedOnByARestore() {
        for (sim in listOf("sim:1", "sim-handle:abc")) for (full in listOf(true, false)) {
            val store = twoLists(folder.newFolder())
            val list = store.lists.value.first { it.offer.url == suggested.url }
            store.setAction(list.rule, ScreeningActions.ALL_LINES, CallAction.REJECT)
            store.setAction(list.rule, sim, CallAction.OFF)
            val backup = store.exportBackup(includePrivate = full)

            // Another phone: its SIM may be another one, or have another name.
            val other = elsewhere()
            other.restoreBackup(backup, withPrivate = full)
            val there = other.lists.value.first { it.offer.url == suggested.url }
            assertEquals("$sim $full", CallAction.OFF, there.actionOnAllLines)
            other.restoreBackup(backup, withPrivate = full)
            val again = other.lists.value.first { it.offer.url == suggested.url }
            assertEquals("$sim $full, second restore", CallAction.OFF, again.actionOnAllLines)

            // This phone, which still has the SIM switched off, gets its choices back.
            store.restoreBackup(backup, withPrivate = full)
            val here = store.lists.value.first { it.offer.url == suggested.url }
            assertEquals("$sim $full", CallAction.REJECT, here.actionOnAllLines)
            assertEquals("$sim $full", CallAction.OFF, here.actions[sim])
        }
    }

    @Test fun whatASimHereHasOffStaysOffWhenTheFileDoesNotNameIt() {
        val store = twoLists()
        val backup = store.exportBackup(includePrivate = true)
        val list = store.lists.value.first { it.offer.url == suggested.url }
        store.setAction(list.rule, "sim:7", CallAction.OFF)
        store.restoreBackup(backup, withPrivate = true)
        assertEquals(CallAction.OFF, store.lists.value.first { it.id == list.id }.actions["sim:7"])
    }

    @Test fun aRestoreTellsWhichListHereBelongsToAnIdInTheFile() {
        val store = twoLists()
        val backup = store.exportBackup(includePrivate = true)
        val other = elsewhere()
        other.restoreBackup(backup, withPrivate = true)
        assertEquals(store.lists.value.map { it.id }.zip(other.lists.value.map { it.id }).toMap(), other.restoredIds)
        assertTrue(other.restoredIds.none { (there, here) -> there == here })
        // A file from before ids were saved.
        (0 until backup.length()).forEach { backup.getJSONObject(it).remove("id") }
        other.restoreBackup(backup, withPrivate = true)
        assertEquals(emptyMap<String, String>(), other.restoredIds)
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
        assertNull(store.hit(number, null))
        undo()
        assertEquals(2, open().lists.value.size)
        assertEquals(true, open().hit(number, null)?.block)
    }

    @Test fun restoreSummaryCountsListsAndSaysWhenAPlainFileAddedThemUnblocked() {
        val store = twoLists()
        val full = store.exportBackup(includePrivate = true)
        val plain = store.exportBackup(includePrivate = false)

        val protectedPhone = elsewhere()
        protectedPhone.restoreBackup(full, withPrivate = true)
        assertEquals(
            SpamRestoreResult(lists = 2, blocking = 1, addedWithoutBlocking = false),
            spamRestoreResult(emptySet(), protectedPhone.lists.value, withPrivate = true),
        )
        val plainPhone = elsewhere()
        plainPhone.restoreBackup(plain, withPrivate = false)
        assertEquals(listOf(false), plainPhone.lists.value.map { it.block })
        assertEquals(
            SpamRestoreResult(lists = 1, blocking = 0, addedWithoutBlocking = true),
            spamRestoreResult(emptySet(), plainPhone.lists.value, withPrivate = false),
        )
        assertNull(spamRestoreResult(emptySet(), emptyList(), withPrivate = false))
    }

    @Test fun plainRestoreNeverChangesTheChoiceOfAListThisPhoneHas() {
        val store = twoLists()
        val backup = store.exportBackup(includePrivate = false)
        val id = store.lists.value.first().id
        for (local in listOf(false, true)) {
            store.setBlock(id, local)
            val other = if (local) CallAction.OFF else CallAction.REJECT
            backup.getJSONObject(0).put("block", !local)
                .put("actions", org.json.JSONObject().put(ScreeningActions.ALL_LINES, other.key))
            assertTrue(store.restoreBackup(backup, withPrivate = false))
            assertEquals(local, store.lists.value.first().block)
        }
    }

    @Test fun plainRestoreNeverRemovesAListThisPhoneHas() {
        val store = twoLists()
        val before = store.lists.value
        assertTrue(store.restoreBackup(org.json.JSONArray(), withPrivate = false))
        assertEquals(before, store.lists.value)
        assertEquals(true, store.find(number, null).any { it.block })
    }

    @Test fun plainRestoreIntoAFullPhoneKeepsItsSuggestedList() {
        val store = open()
        answer = { ok("$number\n") }
        store.add(suggested)
        repeat(SpamListStore.MAX_LISTS - 1) { store.add(offer.copy(url = "https://example.org/$it")) }
        val own = store.lists.value.map { it.offer.url }
        val other = SpamListCatalog.offers.first { it.url != suggested.url }
        val backup = org.json.JSONArray()
        for (url in listOf(other.url, suggested.url)) {
            backup.put(org.json.JSONObject().put("url", url).put("termsAcceptedMs", 5))
        }
        assertTrue(store.restoreBackup(backup, withPrivate = false))
        assertEquals(own, store.lists.value.map { it.offer.url })
    }

    @Test fun repeatingAPlainRestoreNeverStartsBlocking() {
        val full = twoLists().exportBackup(includePrivate = true)
        val other = elsewhere()
        repeat(3) {
            assertTrue(other.restoreBackup(full, withPrivate = false))
            assertEquals(listOf(false), other.lists.value.map { it.block })
        }
    }

    @Test fun repeatingAPlainRestoreKeepsThisPhonesChoicePerLine() {
        val store = twoLists()
        val list = store.lists.value.first { it.offer.url == suggested.url }
        store.setAction(list.rule, ScreeningActions.ALL_LINES, CallAction.REJECT)
        store.setAction(list.rule, "sip:a", CallAction.SILENT)
        val plain = store.exportBackup(includePrivate = false)
        store.setAction(list.rule, ScreeningActions.ALL_LINES, CallAction.WARN)
        store.setAction(list.rule, "sip:a", CallAction.OFF)
        val mine = store.lists.value.first { it.id == list.id }.actions

        val other = elsewhere()
        repeat(3) {
            assertTrue(store.restoreBackup(plain, withPrivate = false))
            assertEquals(mine, store.lists.value.first { it.id == list.id }.actions)
            assertTrue(other.restoreBackup(plain, withPrivate = false))
            assertTrue(other.lists.value.single().actions.values.none { it >= CallAction.SILENT_NOTIFY })
        }
    }

    @Test fun protectedRestoreStillSetsTheChoiceOfAListThisPhoneHas() {
        val store = twoLists()
        val backup = store.exportBackup(includePrivate = true)
        store.setBlock(store.lists.value.first().id, false)
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        assertEquals(true, store.lists.value.first().block)
    }

    @Test fun aListThatFailedOnSizeOrFormatIsNotFetchedAtEveryStart() {
        val id = open().run { add(offer)!!.id }
        val failures = mapOf<SpamListError, () -> SpamListResponse>(
            SpamListError.TOO_LARGE to { throw TooLargeException() },
            SpamListError.NOT_A_LIST to { ok("<html>sign in</html>") },
            // NZ has a generalDesc plan now (#958); a range outside VALIDATED_COUNTRIES is still unsupported.
            SpamListError.UNSUPPORTED_COUNTRY to { ok("+6421*\n") },
            SpamListError.INCOMPLETE to { ok("[\"$number\",") },
        )
        for ((error, response) in failures) {
            answer = response
            open().refresh(id)
            assertEquals(error, open().lists.value.single().error)
            asked = null
            open().refreshMissing()
            assertNull("$error", asked)
        }
        // A network failure may be gone at the next start, and the daily job retries all of them.
        answer = { throw IOException() }
        open().refresh(id)
        asked = null
        open().refreshMissing()
        assertEquals(id, asked?.id)
        answer = { throw TooLargeException() }
        open().refresh(id)
        asked = null
        open().refreshAll()
        assertEquals(id, asked?.id)
    }

    /** A directory where the new file is written makes that write fail, as a full disk would. */
    private fun blockWrites(name: String) = java.io.File(folder.root, "$name.new").apply { assertTrue(mkdirs()) }

    @Test fun anIndexThatCannotBeWrittenChangesNothingAndSaysSo() {
        val store = open()
        val id = store.add(offer)!!.id
        store.refresh(id)
        val before = store.lists.value
        val blocked = blockWrites("lists.json")
        store.setBlock(id, true)
        assertTrue(store.saveFailed.value)
        assertEquals(before, store.lists.value)
        store.remove(id)
        assertEquals(before, store.lists.value)
        assertNotNull(store.hit(number, "1"))
        assertFalse(store.restoreBackup(org.json.JSONArray(), withPrivate = true))
        assertEquals(before, store.lists.value)
        // The new download is not installed when the index cannot record it.
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        assertNotNull(store.hit(number, "1"))
        assertNotNull(open().hit(number, "1"))
        assertTrue(blocked.delete())
        store.setBlock(id, true)
        assertFalse(store.saveFailed.value)
        assertTrue(open().lists.value.single().block)
    }

    @Test fun anAddThatCannotBeSavedInstallsNothingAndSaysWhy() {
        blockWrites("lists.json")
        val store = open()
        assertEquals(AddOutcome.Refused(SpamListError.SAVE_FAILED), store.beginAdd(offer))
        assertEquals(SpamListError.SAVE_FAILED, store.addError.value)
        assertTrue(store.lists.value.isEmpty())
        assertNull(store.hit(number, "1"))
        assertFalse(folder.root.listFiles()!!.any { it.name.endsWith(".txt") })
    }

    @Test fun aCopyThatCannotBeWrittenIsRetriedAtTheNextStart() {
        val id = open().run { add(offer)!!.id }
        val blocked = blockWrites("$id.txt")
        open().refresh(id)
        assertEquals(SpamListError.SAVE_FAILED, open().lists.value.single().error)
        assertTrue(blocked.delete())
        asked = null
        open().refreshMissing()
        assertEquals(id, asked?.id)
    }

    /** The index as written before spans were recorded. */
    private fun dropSpans() {
        val index = folder.root.resolve("lists.json")
        val saved = org.json.JSONArray(index.readText())
        for (i in 0 until saved.length()) saved.getJSONObject(i).remove("coveredCount")
        index.writeText(saved.toString())
    }

    @Test fun oldIndexWithALostCopyComparesRowsWithRows() {
        answer = { ok("+57300*\n+57301*\n") }
        val id = (open().beginAdd(offer) as AddOutcome.Installed).list.id
        dropSpans()
        folder.root.resolve("$id.txt").delete()
        val reopened = open()
        reopened.refreshMissing()
        assertNull(reopened.lists.value.single().error)
        assertTrue(reopened.lists.value.single().hasCopy)
        assertEquals(20_000_000L, reopened.lists.value.single().coveredCount)
    }

    @Test fun oldIndexWithALostCopyStillGuardsTheRowCount() {
        val id = (open().beginAdd(offer) as AddOutcome.Installed).list.id
        dropSpans()
        folder.root.resolve("$id.txt").delete()
        answer = { ok((200..1204).joinToString("\n") { "+1202555%04d".format(it) }) }
        val reopened = open()
        reopened.refreshMissing()
        assertEquals(SpamListError.GREW, reopened.lists.value.single().error)
    }

    @Test fun oldIndexWithItsCopyTakesTheSpanFromTheCopy() {
        answer = { ok("+57300*\n") }
        open().beginAdd(offer)
        dropSpans()
        assertEquals(10_000_000L, open().lists.value.single().coveredCount)
    }

    private fun part(spamLists: Any?) = org.json.JSONObject().apply { if (spamLists != null) put("spamLists", spamLists) }

    @Test fun damagedSpamListPartOfABackupIsRefused() {
        val store = open()
        assertNull(spamListsPart(part(null), store::canRestoreBackup))
        val damaged = listOf<Any>(
            "lists", 3, org.json.JSONObject(), org.json.JSONArray("[1]"), org.json.JSONArray("[null]"),
            org.json.JSONArray("[{}]"), org.json.JSONArray("[{\"url\":5}]"),
        )
        for (bad in damaged) {
            val thrown = runCatching { spamListsPart(part(bad), store::canRestoreBackup) }.exceptionOrNull()
            assertEquals("$bad", BackupFailure.DAMAGED, (thrown as? BackupException)?.failure)
        }
    }

    @Test fun addressesThatAreNotHttpsAndOddFieldsInABackupDoNoHarm() {
        val store = open()
        val odd = org.json.JSONArray(
            "[{\"url\":\"http://example.org/a\",\"block\":true},{\"url\":\"hello\"}," +
                "{\"url\":\"https://example.org/a\",\"block\":\"yes\",\"count\":\"many\",\"termsAcceptedMs\":5}]",
        )
        assertTrue(spamListsPart(part(odd), store::canRestoreBackup) != null)
        assertTrue(store.restoreBackup(odd, withPrivate = true))
        val list = open().lists.value.single()
        assertEquals("https://example.org/a", list.offer.url)
        assertEquals(false, list.block)
        assertEquals(0, list.count)
    }

    @Test(timeout = 10_000) fun aCallWaitsOnlySoLongForTheListsAndThenMatchesNothing() {
        open().beginAdd(offer)
        val starting = SpamListStore(folder.root, { answer() }, { 1_000L })
        assertEquals(false, starting.awaitLoaded(50))
        assertNull(starting.hit(number, null))
        starting.load()
        assertTrue(starting.awaitLoaded(0))
        assertEquals("Mine", starting.hit(number, null)?.offer?.name)
    }

    @Test fun aBrokenIndexDoesNotKeepCallsWaiting() {
        folder.root.resolve("lists.json").writeText("broken")
        assertTrue(open().awaitLoaded(0))
    }

    @Test fun sipRingsWhenTheListsAreNotReadInTime() {
        val source = listOf("", "app/").map { java.io.File("${it}src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt") }
            .first { it.exists() }.readText()
        // The result of the wait is not used: a time-out goes on to the rules and never refuses a call by itself.
        assertTrue(Regex("""\n\s*if \(config\.enabled\) EvenStevenApp\.instance\.spamLists\.awaitLoaded\(SIP_LIST_WAIT_MS\)\n""")
            .containsMatchIn(source))
        assertTrue(source.contains("SIP_LIST_WAIT_MS = 500L"))
    }

    @Test fun addressesAreCheckedAndGitHubPagesBecomeFiles() {
        val page = SpamListCatalog.fromAddress("https://github.com/o/r/blob/main/d/l.txt", "1")!!
        assertEquals("https://raw.githubusercontent.com/o/r/main/d/l.txt", page.url)
        assertEquals("https://github.com/o/r", page.termsUrl)
        for (bad in listOf("http://example.org/a", "https://u:p@example.org/a", "file:///a", "hello", "")) {
            assertNull(bad, SpamListCatalog.fromAddress(bad, "1"))
        }
        assertTrue(SpamListCatalog.offers.all { it.url.startsWith("https://") && it.termsUrl.startsWith("https://") })
        assertEquals(listOf("CallShield", "Lista Hũ"), SpamListCatalog.offers.map { it.name })
    }

    @Test fun retiredSourcesAreNotSuggestedButStillResolveForLegacyBackups() {
        val retired = listOf(
            "https://raw.githubusercontent.com/jhonsu01/OpenCallShield/main/spam_numbers.json" to "57",
            "https://raw.githubusercontent.com/racuna/SpamChile/main/ChileSpam.csv" to "56",
        )
        // Retired feeds stay off the suggestion list, but exact URLs still
        // resolve to their reviewed scope so old indexes and backups validate.
        assertTrue(SpamListCatalog.offers.none { it.url in retired.map { it.first } })
        retired.forEach { (url, country) ->
            val offer = SpamListCatalog.fromAddress(url, country)!!
            assertEquals(country, offer.countryCode)
            assertEquals(setOf(if (country == "57") "CO" else "CL"), offer.scopeCountries)
        }
    }

    private fun actionsOf(store: SpamListStore) = store.lists.value.map { it.actions }

    @Test fun aSavedBlockSwitchBecomesTheChoiceForAllLines() {
        val store = twoLists()
        val index = java.io.File(folder.root, "lists.json")
        val old = org.json.JSONArray(index.readText())
        repeat(old.length()) { old.getJSONObject(it).remove("actions") }
        index.writeText(old.toString())
        val moved = open()
        assertEquals(listOf(mapOf("all" to CallAction.REJECT), emptyMap()), actionsOf(moved))
        val (blocking, warning) = store.lists.value
        val actions = moved.withListActions(ScreeningActions())
        for (line in listOf("sim:1", "sip:a", "all")) {
            assertEquals(CallAction.REJECT, actions.actionFor(line, blocking.rule))
            assertEquals(CallAction.WARN, actions.actionFor(line, warning.rule))
        }
    }

    @Test fun switchAndAllLinesRowAreOneChoiceAndALineKeepsItsOwn() {
        val store = twoLists()
        val list = store.lists.value.first()
        store.setAction(list.rule, "sip:a", CallAction.TONE)
        store.setAction(list.rule, "all", CallAction.SILENT)
        assertEquals(false, store.lists.value.first().block)
        store.setAction(list.rule, "all", CallAction.REJECT)
        assertEquals(true, open().lists.value.first().block)
        store.setBlock(list.id, false)
        val actions = open().withListActions(ScreeningActions())
        assertEquals(CallAction.WARN, actions.actionFor("sim:1", list.rule))
        assertEquals(CallAction.TONE, actions.actionFor("sip:a", list.rule))
        store.setAction(list.rule, "sip:a", null)
        assertEquals(CallAction.WARN, open().withListActions(ScreeningActions()).actionFor("sip:a", list.rule))
    }

    @Test fun aRemovedListLeavesNoChoice() {
        val store = twoLists()
        store.lists.value.forEach { store.remove(it.id) }
        assertEquals(ScreeningActions(), store.withListActions(ScreeningActions()))
    }

    @Test fun backupCarriesTheChoicePerLine() {
        val store = twoLists()
        val list = store.lists.value.first()
        store.setAction(list.rule, "sip:a", CallAction.TONE)
        store.setAction(list.rule, "sip:b", CallAction.SILENT)
        store.setAction(list.rule, "sim-handle:x", CallAction.OFF)
        val chosen = store.lists.value.first().actions

        val other = elsewhere()
        other.restoreBackup(store.exportBackup(includePrivate = true), withPrivate = true)
        // Another phone cannot tell whether that SIM is in it, so the list is off for all lines there.
        val offForAll = mapOf(ScreeningActions.ALL_LINES to CallAction.OFF)
        assertEquals(chosen + offForAll, other.lists.value.first().actions)

        val plain = store.exportBackup(includePrivate = false)
        assertTrue("sim-handle" !in plain.toString())
        // This phone keeps its own choice for a SIM the file does not name.
        store.restoreBackup(plain, withPrivate = false)
        assertEquals(chosen, store.lists.value.first { it.id == list.id }.actions)
        // A readable file could come from anyone: a new list from it stops no call.
        val fresh = elsewhere()
        fresh.restoreBackup(plain, withPrivate = false)
        assertEquals(mapOf("sip:a" to CallAction.TONE) + offForAll, fresh.lists.value.first().actions)
    }

    @Test fun theListNamedIsTheStrictestThatIsOnForTheLine() {
        val store = twoLists().apply { refreshAll() }
        val (first, second) = store.lists.value
        fun named(vararg lines: String) =
            listToName(store.find(number, null), store.withListActions(ScreeningActions()), lines.toList())?.id
        assertEquals(first.id, named("sim:1"))
        store.setAction(first.rule, "sim:1", CallAction.OFF)
        assertEquals(second.id, named("sim:1"))
        assertEquals(first.id, named("sip:a"))
        store.setAction(second.rule, "all", CallAction.OFF)
        assertNull(named("sim:1"))
        // The SIM is not known: only what both would do.
        assertNull(named("sim:1", "sim:2"))
    }

    @Test fun sharedNumberStaysInEveryListsOwnCopyAndLookupKeepsMembership() {
        val store = open()
        answer = { ok("$number\n+12025550144\n") }
        val first = (store.beginAdd(offer.copy(name = "First", url = "https://example.org/a.txt")) as AddOutcome.Installed).list
        answer = { ok("$number\n+12025550145\n") }
        val second = (store.beginAdd(offer.copy(name = "Second", url = "https://example.org/b.txt")) as AddOutcome.Installed).list
        // Each list keeps its own entries: the shared number stays in both copies.
        assertEquals(2, first.count)
        assertEquals(2, second.count)
        assertEquals("$number\n+12025550144\n", folder.root.resolve("${first.id}.txt").readText())
        assertEquals("$number\n+12025550145\n", folder.root.resolve("${second.id}.txt").readText())
        // Lookup keeps membership: both lists still name the shared number.
        assertEquals(listOf("First", "Second"), store.find(number, null).map { it.offer.name }.sorted())
        assertEquals(listOf("First", "Second"), open().find(number, null).map { it.offer.name }.sorted())
    }

    @Test fun sharedNumberIsStillMatchedAfterTheFirstListIsRemovedWithoutRefreshingTheSecond() {
        val store = open()
        answer = { ok("$number\n+12025550144\n") }
        val first = (store.beginAdd(offer.copy(name = "First", url = "https://example.org/a.txt")) as AddOutcome.Installed).list
        answer = { ok("$number\n+12025550145\n") }
        val second = (store.beginAdd(offer.copy(name = "Second", url = "https://example.org/b.txt")) as AddOutcome.Installed).list
        store.remove(first.id)
        // The second list's own copy still names the number; no refresh ran.
        assertEquals(listOf("Second"), store.find(number, null).map { it.offer.name })
        assertEquals(listOf("Second"), open().find(number, null).map { it.offer.name })
        assertEquals("$number\n+12025550145\n", folder.root.resolve("${second.id}.txt").readText())
    }

    @Test fun refreshKeepsEveryListsOwnEntriesIncludingASharedNumber() {
        val store = open()
        answer = { ok("$number\n+12025550144\n") }
        val first = (store.beginAdd(offer.copy(name = "First", url = "https://example.org/a.txt")) as AddOutcome.Installed).list
        answer = { ok("$number\n+12025550145\n") }
        val second = (store.beginAdd(offer.copy(name = "Second", url = "https://example.org/b.txt")) as AddOutcome.Installed).list
        answer = { ok("$number\n+12025550144\n+12025550146\n") }
        store.refresh(first.id)
        assertEquals("$number\n+12025550144\n+12025550146\n", folder.root.resolve("${first.id}.txt").readText())
        assertEquals(listOf("First", "Second"), store.find(number, null).map { it.offer.name }.sorted())
    }

    @Test fun disjointListsStayUnchanged() {
        val store = open()
        answer = { ok("$number\n") }
        val first = (store.beginAdd(offer) as AddOutcome.Installed).list
        val other = offer.copy(name = "Other", url = "https://example.org/b.txt")
        answer = { ok("+12025550144\n+12025550145\n") }
        val second = (store.beginAdd(other) as AddOutcome.Installed).list
        assertEquals(1, first.count)
        assertEquals(2, second.count)
        assertEquals("$number\n", folder.root.resolve("${first.id}.txt").readText())
        assertEquals("+12025550144\n+12025550145\n", folder.root.resolve("${second.id}.txt").readText())
        assertNotNull(store.find(number, null).singleOrNull())
        assertNotNull(store.find("+12025550144", null).singleOrNull())
    }

    @Test fun warnAndBlockAcrossASharedNumberKeepTheirActionsAndTheStrictestOneIsNamed() {
        val store = open()
        answer = { ok("$number\n+12025550144\n") }
        val warn = (store.beginAdd(offer.copy(name = "WarnList", url = "https://example.org/a.txt")) as AddOutcome.Installed).list
        answer = { ok("$number\n+12025550145\n") }
        val block = (store.beginAdd(offer.copy(name = "BlockList", url = "https://example.org/b.txt")) as AddOutcome.Installed).list
        store.setBlock(block.id, true)
        fun actions() = store.withListActions(ScreeningActions())
        fun named(vararg lines: String) =
            listToName(store.find(number, null), actions(), lines.toList())?.offer?.name
        assertEquals("BlockList", named("sim:1"))
        assertEquals(CallAction.REJECT, actions().actionFor("sim:1", block.rule))
        assertEquals(CallAction.WARN, actions().actionFor("sim:1", warn.rule))
        // The block list off on the line leaves the warning list to name it.
        store.setAction(block.rule, "sim:1", CallAction.OFF)
        assertEquals("WarnList", named("sim:1"))
        // Both off: nothing is named, and the shared number still matches both lists.
        store.setAction(warn.rule, "all", CallAction.OFF)
        assertNull(named("sim:1"))
        assertEquals(listOf("BlockList", "WarnList"), store.find(number, null).map { it.offer.name }.sorted())
    }

    @Test fun blockInstalledFirstStillBlocksASharedNumberTheWarnListShares() {
        val store = open()
        answer = { ok("$number\n+12025550144\n") }
        val block = (store.beginAdd(offer.copy(name = "BlockList", url = "https://example.org/a.txt")) as AddOutcome.Installed).list
        answer = { ok("$number\n+12025550145\n") }
        val warn = (store.beginAdd(offer.copy(name = "WarnList", url = "https://example.org/b.txt")) as AddOutcome.Installed).list
        store.setBlock(block.id, true)
        val actions = store.withListActions(ScreeningActions())
        fun named(vararg lines: String) =
            listToName(store.find(number, null), actions, lines.toList())?.offer?.name
        assertEquals("BlockList", named("sim:1"))
        assertEquals(CallAction.REJECT, actions.actionFor("sim:1", block.rule))
        assertEquals(CallAction.WARN, actions.actionFor("sim:1", warn.rule))
    }
}
