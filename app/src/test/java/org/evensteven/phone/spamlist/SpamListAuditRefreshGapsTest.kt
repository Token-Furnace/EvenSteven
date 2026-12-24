package org.evensteven.phone.spamlist

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Audit gaps for #958 invalid-only/cancel/refresh: validators, caps, refusal
 * mappings, stale confirm, dismiss persistence. Synthetic numbers/data only.
 */
class SpamListAuditRefreshGapsTest {
    @get:Rule val folder = TemporaryFolder()

    private val offer = SpamListOffer(
        "Mine", "https://example.org/a.txt", "https://example.org/",
        countryCode = "1", scopeCountries = setOf("US"),
    )
    private val number = "+12025550143"
    private var fetches = 0
    private var asked: SubscribedSpamList? = null
    private var answer: () -> SpamListResponse = { ok("$number\n+12025550144\n+12025550145\n") }
    private var clock = 1_000L
    private fun ok(text: String, etag: String? = "\"v1\"", lastModified: String? = null) =
        SpamListResponse(200, text.toByteArray(), etag, lastModified)

    private fun open(root: java.io.File = folder.root): SpamListStore {
        fetches = 0
        asked = null
        return SpamListStore(root, { asked = it; fetches++; answer() }, { clock }).apply { load() }
    }

    private fun SpamListStore.hit(number: String?, home: String?) = find(number, home).maxByOrNull { it.block }

    @Test fun changedValidatorsAreStoredAndSentBackOnTheNextFetch() {
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        answer = { ok("$number\n+12025550144\n", etag = "\"v9\"", lastModified = "Mon, 01 Jan 2024 00:00:00 GMT") }
        store.refresh(id)
        val refreshed = store.lists.value.single()
        assertEquals("\"v9\"", refreshed.etag)
        assertEquals("Mon, 01 Jan 2024 00:00:00 GMT", refreshed.lastModified)
        // The next fetch is asked with the stored validators (If-None-Match / If-Modified-Since inputs).
        answer = { SpamListResponse(304, null, null, null) }
        store.refresh(id)
        assertEquals("\"v9\"", asked?.etag)
        assertEquals("Mon, 01 Jan 2024 00:00:00 GMT", asked?.lastModified)
        assertEquals("\"v9\"", store.lists.value.single().etag)
        assertEquals("Mon, 01 Jan 2024 00:00:00 GMT", store.lists.value.single().lastModified)
        assertTrue(store.hit(number, null) != null)
    }

    @Test fun installAndPendingCarryTheValidatorsAcrossARestart() {
        val store = open()
        answer = { ok("$number\nbogus-row\n", etag = "\"pe\"", lastModified = "lm-pending") }
        val pending = (store.beginAdd(offer) as AddOutcome.NeedsChoice).pending
        assertEquals("\"pe\"", pending.etag)
        assertEquals("lm-pending", pending.lastModified)
        assertNotNull(store.confirmAddValid(pending))
        val reopened = open()
        assertNull(reopened.pendingAdd.value)
        val installed = reopened.lists.value.single()
        assertEquals("\"pe\"", installed.etag)
        assertEquals("lm-pending", installed.lastModified)
        assertEquals(1, installed.skipped)
    }

    @Test fun three04ClearsTheErrorAndBumpsUpdatedMsWithoutTouchingNumbers() {
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        answer = { throw IOException() }
        store.refresh(id)
        assertEquals(SpamListError.NETWORK, store.lists.value.single().error)
        clock = 999_999L
        answer = { SpamListResponse(304, null, null, null) }
        store.refresh(id)
        val after304 = store.lists.value.single()
        assertNull(after304.error)
        assertEquals(999_999L, after304.updatedMs)
        assertTrue(store.hit(number, null) != null)
    }

    @Test fun three04WithoutACopyFailsServerAndAsksWithoutValidators() {
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        folder.root.resolve("$id.txt").delete()
        val reopened = open()
        answer = { SpamListResponse(304, null, null, null) }
        reopened.refresh(id)
        assertEquals(SpamListError.SERVER, reopened.lists.value.single().error)
        assertNull(asked?.etag)
        assertNull(asked?.lastModified)
        assertFalse(reopened.lists.value.single().hasCopy)
        assertNull(reopened.hit(number, null))
    }

    @Test fun staleConfirmFromAReplacedPendingInstallsNothing() {
        val store = open()
        answer = { ok("$number\nbogus-row\n") }
        val first = (store.beginAdd(offer) as AddOutcome.NeedsChoice).pending
        answer = { ok("+12025550144\nbogus-row\n") }
        val second = (store.beginAdd(offer) as AddOutcome.NeedsChoice).pending
        assertNull(store.confirmAddValid(first))
        assertTrue(store.lists.value.isEmpty())
        assertNotNull(store.confirmAddValid(second))
        assertEquals(1, store.lists.value.single().count)
        // The stale pending from before a restart installs nothing either.
        val reopened = open()
        assertNull(reopened.confirmAddValid(first))
        assertEquals(1, reopened.lists.value.size)
    }

    @Test fun dismissAcrossARestartPersistsNothing() {
        val store = open()
        answer = { ok("$number\nbogus-row\n") }
        store.beginAdd(offer)
        store.dismissPendingAdd()
        assertNull(store.pendingAdd.value)
        val reopened = open()
        assertTrue(reopened.lists.value.isEmpty())
        assertNull(reopened.pendingAdd.value)
        assertFalse(folder.root.resolve("lists.json").exists())
        assertEquals(emptyList<String>(), folder.root.walk().filter { it.name.endsWith(".txt") }.map { it.name }.toList())
    }

    @Test fun beginAddRefusalsMapEveryDownloadFailureAndPersistNothing() {
        val cases = listOf(
            "web-page" to { ok("<html><body>sign in</body></html>") },
            "incomplete" to { ok("[\"$number\",") },
            "unsupported" to { ok("+442079460958\n") },
            "too-large-exception" to { throw TooLargeException() },
            "server-error" to { SpamListResponse(404, null, null, null) },
            "io-error" to { throw IOException() },
            "bad-address" to { throw IllegalArgumentException("port out of range") },
        )
        val expected = mapOf(
            "web-page" to SpamListError.NOT_A_LIST,
            "incomplete" to SpamListError.INCOMPLETE,
            "unsupported" to SpamListError.UNSUPPORTED_COUNTRY,
            "too-large-exception" to SpamListError.TOO_LARGE,
            "server-error" to SpamListError.SERVER,
            "io-error" to SpamListError.NETWORK,
            "bad-address" to SpamListError.NETWORK,
        )
        for ((name, response) in cases) {
            val root = folder.newFolder(name.replace('-', '_'))
            answer = response
            val store = open(root)
            val outcome = store.beginAdd(offer)
            assertEquals(name, AddOutcome.Refused(expected.getValue(name)), outcome)
            assertTrue(name, store.addError.value == expected.getValue(name))
            assertTrue(name, store.lists.value.isEmpty())
            assertNull(name, store.pendingAdd.value)
            assertNull(name, store.addRefusal.value)
            assertTrue(name, root.walk().filter { it.name.endsWith(".txt") }.none())
        }
    }

    @Test fun refreshMissingSkipsShrankAndGrewErrors() {
        answer = { ok("$number\n+12025550144\n+12025550145\n") }
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        answer = { ok("+12025550199\n") }
        store.refresh(id)
        assertEquals(SpamListError.SHRANK, store.lists.value.single().error)
        asked = null
        store.refreshMissing()
        assertNull(asked)
        answer = { ok((200..1204).joinToString("\n") { "+1202555%04d".format(it) }) }
        store.refresh(id)
        assertEquals(SpamListError.GREW, store.lists.value.single().error)
        asked = null
        store.refreshMissing()
        assertNull(asked)
    }

    @Test fun manualRefreshAcceptsAShrunkList() {
        answer = { ok("$number\n+12025550144\n+12025550145\n") }
        val store = open()
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        answer = { ok("+12025550199\n") }
        store.refresh(id, userAsked = true)
        val refreshed = store.lists.value.single()
        assertNull(refreshed.error)
        assertEquals(1, refreshed.count)
        assertTrue(store.hit("+12025550199", null) != null)
        assertNull(store.hit(number, null))
    }

    @Test fun futureTermsAcceptanceInABackupIsTakenAsIs() {
        val future = 4_000_000_000_000L
        val entry = org.json.JSONObject().put("url", offer.url).put("termsAcceptedMs", future)
        val store = open()
        store.add(offer)
        assertTrue(store.restoreBackup(org.json.JSONArray().put(entry), withPrivate = true))
        assertEquals(future, store.lists.value.single().termsAcceptedMs)
        // A plain file's future stamp on a suggested list still lets a fresh phone download it.
        val suggested = SpamListCatalog.offers.first()
        val suggestedEntry = org.json.JSONObject().put("url", suggested.url).put("termsAcceptedMs", future)
        val freshRoot = folder.newFolder("fresh")
        var downloads = 0
        val counting = SpamListStore(freshRoot, { downloads++; answer() }, { 1_000L }).apply { load() }
        assertTrue(counting.restoreBackup(org.json.JSONArray().put(suggestedEntry), withPrivate = false))
        assertEquals(future, counting.lists.value.single().termsAcceptedMs)
        counting.refreshMissing()
        assertEquals(1, downloads)
        assertTrue(counting.lists.value.single().hasCopy)
    }
}
