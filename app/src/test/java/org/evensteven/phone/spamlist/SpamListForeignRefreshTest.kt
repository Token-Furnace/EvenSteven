package org.evensteven.phone.spamlist

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * #958 acceptance: a refresh whose rows are all foreign must keep the last good
 * copy, scope and matching; the foreign numbers never enter matching. Both the
 * scheduled refresh and the manual (Update now, userAsked) path are pinned per
 * foreign class, each followed by a reopen on the same directory.
 */
class SpamListForeignRefreshTest {
    @get:Rule val folder = TemporaryFolder()

    private val usCa = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/",
        countryCode = "1", scopeCountries = setOf("US", "CA"))
    private val usOnly = usCa.copy(scopeCountries = setOf("US"))
    private var answer: () -> SpamListResponse = { ok("+12025550143\n+12025550144\n") }
    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun open(offer: SpamListOffer = usCa) =
        SpamListStore(folder.root, { answer() }, { 1_000L }).apply { load() }

    private fun install(offer: SpamListOffer = usCa): Pair<SpamListStore, String> {
        val store = open(offer)
        val id = (store.beginAdd(offer) as AddOutcome.Installed).list.id
        return store to id
    }

    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private fun entry(id: String): JSONObject {
        val index = org.json.JSONArray(File(folder.root, "lists.json").readText())
        return (0 until index.length()).map { index.getJSONObject(it) }.single { it.getString("id") == id }
    }

    private fun fields(id: String): Map<String, Any?> {
        val o = entry(id)
        return mapOf(
            "scopeCountries" to o.getString("scopeCountries"), "count" to o.getInt("count"),
            "coveredCount" to o.optLong("coveredCount"), "etag" to o.opt("etag"),
            "lastModified" to o.opt("lastModified"), "skipped" to o.getInt("skipped"),
        )
    }

    /**
     * Scheduled refresh(id) then manual refresh(id, userAsked=true), feed [feed] holding only
     * foreign rows: last-good bytes, index fields (validators untouched), original matching kept,
     * foreign never matching, error [error] — each path followed by a reopen.
     */
    private fun foreignOnlyKeepsLastGood(offer: SpamListOffer, feed: String, foreign: String, error: SpamListError) {
        val (store, id) = install(offer)
        val snapshot = File(folder.root, "$id.txt")
        val before = snapshot.readBytes()
        val beforeSha = sha(snapshot)
        val beforeFields = fields(id)
        assertTrue(store.find("+12025550143", null).isNotEmpty())

        answer = { SpamListResponse(200, feed.toByteArray(), "\"v2\"", "Wed, 24 Dec 2026 00:00:00 GMT") }
        store.refresh(id) // scheduled
        assertEquals(error, store.lists.value.single().error)
        assertArrayEquals(before, snapshot.readBytes())
        assertTrue(beforeSha.contentEquals(sha(snapshot)))
        assertEquals(beforeFields, fields(id))
        assertTrue(store.find("+12025550143", null).isNotEmpty())
        assertTrue(store.find(foreign, null).isEmpty())
        val reopened = SpamListStore(folder.root, { answer() }, { 1_000L }).apply { load() }
        assertEquals(error, reopened.lists.value.single().error)
        assertArrayEquals(before, snapshot.readBytes())
        assertTrue(reopened.find("+12025550143", null).isNotEmpty())
        assertTrue(reopened.find(foreign, null).isEmpty())

        store.refresh(id, userAsked = true) // manual Update now
        assertEquals(error, store.lists.value.single().error)
        assertArrayEquals(before, snapshot.readBytes())
        assertEquals(beforeFields, fields(id))
        assertTrue(store.find("+12025550143", null).isNotEmpty())
        assertTrue(store.find(foreign, null).isEmpty())
        val again = SpamListStore(folder.root, { answer() }, { 1_000L }).apply { load() }
        assertEquals(error, again.lists.value.single().error)
        assertArrayEquals(before, snapshot.readBytes())
        assertTrue(again.find("+12025550143", null).isNotEmpty())
        assertTrue(again.find(foreign, null).isEmpty())
    }

    @Test fun validatedCountryForeignRefreshKeepsLastGoodOnBothPaths() {
        foreignOnlyKeepsLastGood(usCa, "+56912345678\n+56987654321\n", "+56912345678", SpamListError.NOT_A_LIST)
    }

    @Test fun unsupportedCountryForeignRefreshKeepsLastGoodOnBothPaths() {
        foreignOnlyKeepsLastGood(usCa, "+442079460958\n+441632960961\n", "+442079460958", SpamListError.UNSUPPORTED_COUNTRY)
    }

    @Test fun foreignRangesFromAnUnsupportedCountryKeepLastGoodOnBothPaths() {
        foreignOnlyKeepsLastGood(usCa, "+4420*\n+44163*\n", "+44201234567", SpamListError.UNSUPPORTED_COUNTRY)
    }

    @Test fun foreignRangeFromAValidatedCountryKeepsLastGoodOnBothPaths() {
        foreignOnlyKeepsLastGood(usCa, "+56912345*\n", "+56912345678", SpamListError.NOT_A_LIST)
    }

    @Test fun tollFreeUnderUSOnlyScopeIsForeignAndKeepsLastGoodOnBothPaths() {
        // Observed: toll-free NPAs belong to no country in the tables, so countryForInternationalDigits
        // returns null and isFromUnsupportedCountry's null guard (SpamList.kt:180) does not count
        // the rows as unsupported; all rows rejected -> MOSTLY_UNREADABLE -> NOT_A_LIST.
        foreignOnlyKeepsLastGood(usOnly, "+18005550199\n+18005550198\n", "+18005550199", SpamListError.NOT_A_LIST)
    }

    @Test fun tollFreeUnderSharedUSCanadaScopeIsAdmittedByDesign() {
        val (store, id) = install(usCa)
        val snapshot = File(folder.root, "$id.txt")
        val before = snapshot.readBytes()
        answer = { SpamListResponse(200, "+18005550199\n".toByteArray(), "\"v2\"", null) }
        store.refresh(id) // scheduled
        assertNull(store.lists.value.single().error)
        assertTrue(store.find("+18005550199", null).isNotEmpty())
        val reopened = SpamListStore(folder.root, { answer() }, { 1_000L }).apply { load() }
        assertNull(reopened.lists.value.single().error)
        assertTrue(reopened.find("+18005550199", null).isNotEmpty())
        // By-design admission replaces the snapshot: the feed's rows are the list now (pinned observed).
        assertTrue(reopened.find("+12025550143", null).isEmpty())
        store.refresh(id, userAsked = true)
        assertNull(store.lists.value.single().error)
        assertTrue(store.find("+18005550199", null).isNotEmpty())
        assertTrue(before.size != snapshot.readBytes().size || !before.contentEquals(snapshot.readBytes()))
    }
}
