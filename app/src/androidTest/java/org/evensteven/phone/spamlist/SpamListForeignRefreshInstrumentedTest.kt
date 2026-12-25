package org.evensteven.phone.spamlist

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert
import org.junit.Test
import java.io.File

/**
 * L4 device proof: zero-valid FOREIGN refresh keeps last-good through the
 * PRODUCTION store on a real device, injected synthetic responses, no network.
 * Isolated subdir only; the real filesDir/spam-lists is never touched.
 *
 * Entry points (production wiring, cited): scheduled = SpamListRefreshJob.onStartJob
 * refreshAll() -> SpamListStore.refresh(id) default userAsked=false
 * (SpamListRefreshJob.kt:18, SpamListStore.kt:474) and startup
 * EvenStevenApp.kt:504 refreshMissing() -> refresh default; manual =
 * SettingsSpamListsSection.kt:118 onUpdateNow -> refresh(id, userAsked=true).
 */
class SpamListForeignRefreshInstrumentedTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir get() = File(ctx.filesDir, "spamlist-foreign-audit-test")

    private fun wipe() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    private fun store(fetch: (SubscribedSpamList) -> SpamListResponse) =
        SpamListStore(dir, fetch, { 1_000L }).apply { load() }

    private fun entryFields(id: String): Map<String, Any?> {
        val index = org.json.JSONArray(File(dir, "lists.json").readText())
        val o = (0 until index.length()).map { index.getJSONObject(it) }.single { it.getString("id") == id }
        return mapOf(
            "scopeCountries" to o.getString("scopeCountries"), "count" to o.getInt("count"),
            "coveredCount" to o.optLong("coveredCount"),
        )
    }

    @Test fun foreignOnlyRefreshKeepsLastGoodThroughTheProductionStore() {
        wipe()
        try {
            val usCa = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/",
                countryCode = "1", scopeCountries = setOf("US", "CA"))
            var feed: () -> SpamListResponse = {
                SpamListResponse(200, "+12025550143\n+12025550144\n".toByteArray(), "\"v1\"", null)
            }
            val s = store { feed() }
            val outcome = s.beginAdd(usCa) as AddOutcome.Installed
            val id = outcome.list.id
            val snapshot = File(dir, "$id.txt")
            val before = snapshot.readBytes()
            val fieldsBefore = entryFields(id)
            Assert.assertTrue(s.find("+12025550143", null).isNotEmpty())

            // response2: exclusively foreign well-formed rows (validated-country foreign).
            feed = { SpamListResponse(200, "+56912345678\n+56987654321\n".toByteArray(), "\"v2\"", null) }
            s.refresh(id) // scheduled path
            Assert.assertEquals(SpamListError.NOT_A_LIST, s.lists.value.single().error)
            Assert.assertArrayEquals(before, snapshot.readBytes())
            Assert.assertEquals(fieldsBefore, entryFields(id))
            Assert.assertTrue(s.find("+12025550143", null).isNotEmpty())
            Assert.assertTrue(s.find("+56912345678", null).isEmpty())

            s.refresh(id, userAsked = true) // manual Update now
            Assert.assertEquals(SpamListError.NOT_A_LIST, s.lists.value.single().error)
            Assert.assertArrayEquals(before, snapshot.readBytes())
            Assert.assertTrue(s.find("+12025550143", null).isNotEmpty())
            Assert.assertTrue(s.find("+56912345678", null).isEmpty())

            // reopen: loaded identical, matching identical, foreign still rejected; no unexpected fetch.
            val reopened = store { throw AssertionError("unexpected fetch after reopen") }
            Assert.assertEquals(SpamListError.NOT_A_LIST, reopened.lists.value.single().error)
            Assert.assertArrayEquals(before, snapshot.readBytes())
            Assert.assertTrue(reopened.find("+12025550143", null).isNotEmpty())
            Assert.assertTrue(reopened.find("+56912345678", null).isEmpty())
            Assert.assertEquals(fieldsBefore, entryFields(id))
        } finally {
            wipe()
        }
    }

    @Test fun unsupportedCountryForeignRefreshKeepsLastGoodThroughTheProductionStore() {
        wipe()
        try {
            val usCa = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/",
                countryCode = "1", scopeCountries = setOf("US", "CA"))
            var feed: () -> SpamListResponse = {
                SpamListResponse(200, "+12025550143\n+12025550144\n".toByteArray(), "\"v1\"", null)
            }
            val s = store { feed() }
            val id = (s.beginAdd(usCa) as AddOutcome.Installed).list.id
            val snapshot = File(dir, "$id.txt")
            val before = snapshot.readBytes()
            val fieldsBefore = entryFields(id)
            feed = { SpamListResponse(200, "+442079460958\n".toByteArray(), "\"v2\"", null) }
            s.refresh(id)
            Assert.assertEquals(SpamListError.UNSUPPORTED_COUNTRY, s.lists.value.single().error)
            Assert.assertArrayEquals(before, snapshot.readBytes())
            Assert.assertEquals(fieldsBefore, entryFields(id))
            Assert.assertTrue(s.find("+12025550143", null).isNotEmpty())
            Assert.assertTrue(s.find("+442079460958", null).isEmpty())
            s.refresh(id, userAsked = true)
            Assert.assertEquals(SpamListError.UNSUPPORTED_COUNTRY, s.lists.value.single().error)
            Assert.assertArrayEquals(before, snapshot.readBytes())
            val reopened = store { throw AssertionError("unexpected fetch after reopen") }
            Assert.assertEquals(SpamListError.UNSUPPORTED_COUNTRY, reopened.lists.value.single().error)
            Assert.assertArrayEquals(before, snapshot.readBytes())
            Assert.assertTrue(reopened.find("+12025550143", null).isNotEmpty())
            Assert.assertTrue(reopened.find("+442079460958", null).isEmpty())
        } finally {
            wipe()
        }
    }
}
