package org.evensteven.phone.spamlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #958 validation choice flow: clean installs in one step; invalid rows on the
 * first add hold an explicit choice with nothing persisted; confirm installs
 * the exact validated snapshot with no second fetch; a refresh installs the
 * readable rows by itself and only counts the skipped ones.
 */
class SpamListChoiceFlowTest {
    @get:Rule val folder = TemporaryFolder()

    private val offer = SpamListOffer(
        "Mine", "https://example.org/a.txt", "https://example.org/",
        countryCode = "1", scopeCountries = setOf("US", "CA"),
    )
    private var fetches = 0
    private var answer: () -> SpamListResponse = { ok("+12025550143\n+12025550144\n") }
    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun SpamListStore.hit(number: String?, home: String?) = find(number, home).maxByOrNull { it.block }
    private fun open() = SpamListStore(folder.root, { fetches++; answer() }, { 1_000L }).apply { load() }

    @Test fun cleanListInstallsInOneStepWithOneFetch() {
        val store = open()
        val outcome = store.beginAdd(offer)
        val installed = (outcome as AddOutcome.Installed).list
        assertEquals(1, fetches)
        assertEquals(2, installed.count)
        assertEquals(1_000L, installed.termsAcceptedMs)
        assertEquals(1, open().lists.value.size)
        assertTrue(store.hit("+12025550143", null) != null)
    }

    @Test fun invalidRowsHoldChoiceWithNothingPersisted() {
        answer = { ok("+12025550143\n+14165550143\nnot-a-number\n+19995550143\n+12025550143\n") }
        val store = open()
        val pending = (store.beginAdd(offer) as AddOutcome.NeedsChoice).pending
        assertEquals(2, pending.validCount) // US + CA both in scope {"US","CA"}
        assertEquals(2, pending.rejectedCount) // garbage + unknown area code
        assertEquals(1, pending.duplicateCount)
        // Nothing persisted: no subscription, no acceptance, no copy file.
        assertTrue(store.lists.value.isEmpty())
        assertSame(pending, store.pendingAdd.value)
        assertEquals(emptyList<String>(), folder.root.walk().filter { it.name.endsWith(".txt") }.map { it.name }.toList())
        val installed = store.confirmAddValid(pending)!!
        assertEquals(1, fetches) // confirm must not fetch again
        assertEquals(2, installed.count)
        assertTrue(store.hit("+14165550143", null) != null)
        assertNull(store.hit("+19995550143", null))
    }

    @Test fun dismissingChoiceInstallsNothing() {
        answer = { ok("+12025550143\nbogus-row-here\n") }
        val store = open()
        store.beginAdd(offer)
        store.dismissPendingAdd()
        assertNull(store.pendingAdd.value)
        assertTrue(store.lists.value.isEmpty())
        assertTrue(open().lists.value.isEmpty())
    }

    @Test fun zeroValidIsRefusedWithExplanationError() {
        answer = { ok("garbage-one\ngarbage-two\n") }
        val store = open()
        val outcome = store.beginAdd(offer)
        assertEquals(AddOutcome.Refused(SpamListError.NOT_A_LIST), outcome)
        assertTrue(store.lists.value.isEmpty())
        assertEquals(SpamListError.NOT_A_LIST, store.addError.value)
    }

    @Test fun duplicatesAloneInstallClean() {
        answer = { ok("+12025550143\n+12025550143\n202-555-0144\n") }
        val store = open()
        val outcome = store.beginAdd(offer)
        val installed = (outcome as AddOutcome.Installed).list
        assertEquals(2, installed.count)
        assertEquals(1, fetches)
    }

    @Test fun refreshWithInvalidRowsInstallsValidRowsAtOnceAndSavesSkipped() {
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        answer = { ok("+12025550199\n+12025550198\nbroken-row\n") }
        store.refresh(id)
        val refreshed = store.lists.value.single()
        assertEquals(2, refreshed.count)
        assertEquals(1, refreshed.skipped)
        assertNull(refreshed.error)
        assertNull(store.pendingAdd.value)
        assertTrue(store.hit("+12025550199", null) != null)
        assertNull(store.hit("+12025550143", null))
        // The skipped count survives a restart.
        assertEquals(1, open().lists.value.single().skipped)
    }

    @Test fun oneBadRowInAHundredAsksOnceThenRefreshInstallsByItself() {
        answer = { ok((100..198).joinToString("\n") { "+1202555%04d".format(it) } + "\nbad-row\n") }
        val store = open()
        val pending = (store.beginAdd(offer) as AddOutcome.NeedsChoice).pending
        assertEquals(99, pending.validCount)
        assertEquals(1, pending.rejectedCount)
        val installed = store.confirmAddValid(pending)!!
        assertEquals(99, installed.count)
        assertEquals(1, installed.skipped)
        assertEquals(1, open().lists.value.single().skipped)
        // A refresh skips the same bad row without asking.
        answer = { ok((100..199).joinToString("\n") { "+1202555%04d".format(it) } + "\nbad-row\n") }
        store.refresh(installed.id)
        val refreshed = store.lists.value.single()
        assertEquals(100, refreshed.count)
        assertEquals(1, refreshed.skipped)
        assertNull(store.pendingAdd.value)
    }

    @Test fun listAcceptedWithMoreBadThanGoodRowsStillRefreshes() {
        val rows = (100..139).joinToString("\n") { "+1202555%04d".format(it) } + "\nbad-row".repeat(60)
        answer = { ok(rows) }
        val store = open()
        val id = store.confirmAddValid((store.beginAdd(offer) as AddOutcome.NeedsChoice).pending)!!.id
        store.refresh(id)
        val refreshed = store.lists.value.single()
        assertNull(refreshed.error)
        assertEquals(40, refreshed.count)
        assertEquals(60, refreshed.skipped)
        // A web page is no list, even when a number stands on a line of its own.
        for (page in listOf("<html>sign in</html>", "Please sign in\n<!DOCTYPE html>\n<p>\n+12025550199\n</p>")) {
            answer = { ok(page) }
            store.refresh(id, userAsked = true)
            assertEquals(SpamListError.NOT_A_LIST, store.lists.value.single().error)
            assertTrue(store.hit("+12025550100", null) != null)
        }
    }

    @Test fun typedAddressKeepsItsOpenScopeOnRefresh() {
        val typed = offer.copy(url = "https://example.org/b.txt", scopeCountries = emptySet())
        answer = { ok("+12025550143\n+14165550143\n") }
        val store = open()
        store.beginAdd(typed)
        // Also after a restart: the saved empty scope is not replaced by a guess.
        val reopened = open()
        val list = reopened.lists.value.single()
        reopened.refresh(list.id)
        assertEquals(2, reopened.lists.value.single().count)
        assertEquals(0, reopened.lists.value.single().skipped)
    }

    @Test fun declaredScopeSurvivesRestartAndRefresh() {
        open().beginAdd(offer.copy(scopeCountries = setOf("US")))
        val store = open()
        assertEquals(setOf("US"), store.lists.value.single().scopeCountries)
        answer = { ok("+12025550143\n+12025550144\n+14165550143\n") }
        store.refresh(store.lists.value.single().id)
        assertEquals(2, store.lists.value.single().count)
        assertEquals(1, store.lists.value.single().skipped)
    }

    @Test fun oldIndexWithPendingFieldsStillLoads() {
        val store = open()
        store.add(offer)
        val index = folder.root.resolve("lists.json")
        val saved = org.json.JSONArray(index.readText())
        saved.getJSONObject(0)
            .put("pendingValid", 3).put("pendingRejected", 1).put("pendingHash", "abc")
        index.writeText(saved.toString())
        val reopened = open()
        assertEquals(1, reopened.lists.value.size)
        assertEquals(0, reopened.lists.value.single().skipped)
    }

    @Test fun otherListsStayUsableDuringASlowDownload() {
        val store = open()
        store.beginAdd(offer)
        val id = store.lists.value.single().id
        answer = {
            // Another thread changes a list while this download runs.
            val other = kotlin.concurrent.thread { store.setBlock(id, true) }
            other.join(5_000)
            assertTrue(!other.isAlive)
            ok("+12025550145\n")
        }
        store.beginAdd(offer.copy(url = "https://example.org/c.txt"))
        assertEquals(2, store.lists.value.size)
        assertTrue(store.lists.value.first().block)
    }
}
