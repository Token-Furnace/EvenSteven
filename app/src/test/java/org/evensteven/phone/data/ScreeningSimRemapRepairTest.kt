package org.evensteven.phone.data

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.spamlist.SpamListOffer
import org.evensteven.phone.spamlist.SpamListResponse
import org.evensteven.phone.spamlist.SpamListStore
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * ES958 repair: restored per-line choices must follow their SIM line by
 * identity proof, never by the file phone's subscription integer alone.
 */
class ScreeningSimRemapRepairTest {

    @get:Rule val folder = TemporaryFolder()

    private val hidden = CallRule.HIDDEN

    private fun actions(vararg rows: Triple<String, CallRule, CallAction>): ScreeningActions =
        rows.fold(ScreeningActions()) { acc, (line, rule, action) -> acc.with(line, rule, action) }

    @Test fun `proven same subscription keeps its row`() {
        val input = actions(Triple("sim:1", hidden, CallAction.REJECT))
        val out = remapSimLines(input, trustedSame = setOf(1), subRemap = emptyMap(), hereHandles = emptySet(), keepSimHandles = false, importedLines = input.choices.keys)
        assertEquals(CallAction.REJECT, out.actionFor("sim:1", hidden))
    }

    @Test fun `swapped subscriptions follow their lines`() {
        // File: line identity A had sub 1 (reject), line B had sub 2 (silent).
        // Here the same lines hold the opposite integers.
        val input = actions(
            Triple("sim:1", hidden, CallAction.REJECT),
            Triple("sim:2", hidden, CallAction.SILENT),
        )
        val out = remapSimLines(input, trustedSame = emptySet(), subRemap = mapOf(1 to 2, 2 to 1), hereHandles = emptySet(), keepSimHandles = false, importedLines = input.choices.keys)
        assertEquals(CallAction.REJECT, out.actionFor("sim:2", hidden))
        assertEquals(CallAction.SILENT, out.actionFor("sim:1", hidden))
    }

    @Test fun `reused integer for a different SIM drops instead of applying`() {
        // File sub 9 is not proven to be any SIM here (reused/unknown line):
        // the reject must not land on whatever SIM holds 9 here.
        val input = actions(
            Triple("sim:9", hidden, CallAction.REJECT),
            Triple("all", hidden, CallAction.WARN),
        )
        val out = remapSimLines(input, trustedSame = emptySet(), subRemap = emptyMap(), hereHandles = emptySet(), keepSimHandles = false, importedLines = input.choices.keys)
        assertEquals(null, out.choices["sim:9"])
        assertEquals(CallAction.WARN, out.actionFor("sim:9", hidden))
    }

    @Test fun `missing proof drops every sim row but keeps sip all and unknown`() {
        // Plain file (or legacy protected file without simLines): no trust map.
        val input = actions(
            Triple("sim:1", hidden, CallAction.REJECT),
            Triple("sim-slot:0", hidden, CallAction.REJECT),
            Triple("sip:account-a", hidden, CallAction.TONE),
            Triple("all", hidden, CallAction.SILENT_NOTIFY),
            Triple("sim:unknown", hidden, CallAction.OFF),
        )
        val out = remapSimLines(input, trustedSame = emptySet(), subRemap = emptyMap(), hereHandles = emptySet(), keepSimHandles = false, importedLines = input.choices.keys)
        assertEquals(setOf("sip:account-a", "all", "sim:unknown"), out.choices.keys)
    }

    @Test fun `sim handle rows survive only protected restore for a handle this phone has`() {
        val input = actions(Triple("sim-handle:here-1", hidden, CallAction.REJECT))
        val protectedHere = remapSimLines(input, trustedSame = emptySet(), subRemap = emptyMap(), hereHandles = setOf("here-1"), keepSimHandles = true, importedLines = input.choices.keys)
        assertEquals(CallAction.REJECT, protectedHere.actionFor("sim-handle:here-1", hidden))
        val plain = remapSimLines(input, trustedSame = emptySet(), subRemap = emptyMap(), hereHandles = setOf("here-1"), keepSimHandles = false, importedLines = input.choices.keys)
        assertEquals(emptyMap<String, Map<CallRule, CallAction>>(), plain.choices)
        val foreign = remapSimLines(input, trustedSame = emptySet(), subRemap = emptyMap(), hereHandles = setOf("other"), keepSimHandles = true, importedLines = input.choices.keys)
        assertEquals(emptyMap<String, Map<CallRule, CallAction>>(), foreign.choices)
    }

    @Test fun `remap collision keeps the strictest choice`() {
        val input = actions(
            Triple("sim:1", hidden, CallAction.WARN),
            Triple("sim:5", hidden, CallAction.REJECT),
        )
        val out = remapSimLines(input, trustedSame = setOf(1), subRemap = mapOf(5 to 1), hereHandles = emptySet(), keepSimHandles = false, importedLines = input.choices.keys)
        assertEquals(CallAction.REJECT, out.actionFor("sim:1", hidden))
    }

    @Test fun `spam list actions remap by the same proof`() {
        val input = mapOf(
            "sim:3" to CallAction.REJECT,
            "sim:4" to CallAction.SILENT,
            "sip:account-a" to CallAction.TONE,
        )
        val out = remapSimActionsMap(input, trustedSame = emptySet(), subRemap = mapOf(3 to 7), hereHandles = emptySet(), keepSimHandles = false)
        assertEquals(mapOf("sim:7" to CallAction.REJECT, "sip:account-a" to CallAction.TONE), out)
    }

    @Test fun `ring settings follow their proven line and collisions drop`() {
        val reject = org.evensteven.phone.ui.ring.AccountRingSettings.DEFAULT
        val silent = reject.copy(silent = true)
        val input = mapOf(
            "sim:3" to reject,
            "sim:9" to silent,
            "sip:account-a" to silent,
        )
        val out = remapRingSimKeys(input, trustedSame = emptySet(), subRemap = mapOf(3 to 7), hereHandles = emptySet(), keepSimHandles = false, importedKeys = input.keys)
        assertEquals(mapOf("sim:7" to reject, "sip:account-a" to silent), out)

        val collided = remapRingSimKeys(
            mapOf("sim:1" to reject, "sim:5" to silent),
            trustedSame = setOf(1), subRemap = mapOf(5 to 1), hereHandles = emptySet(), keepSimHandles = false,
            importedKeys = setOf("sim:1", "sim:5"),
        )
        assertEquals(emptyMap<String, org.evensteven.phone.ui.ring.AccountRingSettings>(), collided)
    }

    // ---- ES958 repair-review regression: local rows are never remapped ----

    @Test fun `screening remap leaves local-only rows untouched`() {
        val input = actions(
            Triple("sim:1", hidden, CallAction.REJECT),
            Triple("sim:5", hidden, CallAction.SILENT),
        )
        // Nothing imported (absent part / local data only): unchanged.
        val none = remapSimLines(input, trustedSame = emptySet(), subRemap = mapOf(5 to 2), hereHandles = emptySet(), keepSimHandles = false, importedLines = emptySet())
        assertEquals(input, none)
        // Only sim:5 was imported: it follows the proof, local sim:1 stays.
        val some = remapSimLines(input, trustedSame = emptySet(), subRemap = mapOf(5 to 2), hereHandles = emptySet(), keepSimHandles = false, importedLines = setOf("sim:5"))
        assertEquals(CallAction.REJECT, some.actionFor("sim:1", hidden))
        assertEquals(CallAction.SILENT, some.actionFor("sim:2", hidden))
        assertEquals(null, some.choices["sim:5"])
    }

    @Test fun `ring remap keeps the screening tone key verbatim`() {
        val reject = org.evensteven.phone.ui.ring.AccountRingSettings.DEFAULT
        val silent = reject.copy(silent = true)
        val input = mapOf(
            "screening" to reject,
            "sim:5" to silent,
        )
        val out = remapRingSimKeys(input, trustedSame = emptySet(), subRemap = mapOf(5 to 2), hereHandles = emptySet(), keepSimHandles = false, importedKeys = input.keys)
        assertEquals(mapOf("screening" to reject, "sim:2" to silent), out)
    }

    @Test fun `ring remap leaves local-only entries untouched`() {
        val a = org.evensteven.phone.ui.ring.AccountRingSettings.DEFAULT
        val b = a.copy(silent = true)
        val input = mapOf("sim:1" to a, "sim:5" to b)
        val none = remapRingSimKeys(input, trustedSame = emptySet(), subRemap = mapOf(1 to 2, 5 to 2), hereHandles = emptySet(), keepSimHandles = false, importedKeys = emptySet())
        assertEquals(input, none)
        val some = remapRingSimKeys(input, trustedSame = emptySet(), subRemap = mapOf(1 to 2, 5 to 2), hereHandles = emptySet(), keepSimHandles = false, importedKeys = setOf("sim:5"))
        assertEquals(mapOf("sim:1" to a, "sim:2" to b), some)
    }

    @Test fun `spam remap only touches imported lists`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val imported = store.add(offer)!!
        val localOffer = SpamListOffer("Local", "https://example.org/b.txt", "https://example.org/", countryCode = "1")
        val local = store.add(localOffer)!!
        store.setAction(imported.rule, "sim:5", CallAction.REJECT)
        store.setAction(local.rule, "sim:5", CallAction.SILENT)
        store.setAction(local.rule, "sim:1", CallAction.TONE)

        // Absent spam part (no imported lists): nothing changes anywhere.
        assertTrue(store.remapSimActionsAfterRestore(emptySet(), mapOf(5 to 2), emptySet(), false, emptySet()))
        assertEquals(CallAction.REJECT, store.lists.value.first { it.id == imported.id }.actions["sim:5"])

        // Merged local-only + imported: only the imported list follows
        // the proof (sim:5 -> sim:2); the local list keeps its choices
        // byte-identical even though the same proof would move them.
        assertTrue(store.remapSimActionsAfterRestore(emptySet(), mapOf(5 to 2, 1 to 9), emptySet(), false, setOf(imported.id)))
        val afterImported = store.lists.value.first { it.id == imported.id }
        assertEquals(CallAction.REJECT, afterImported.actions["sim:2"])
        assertEquals(null, afterImported.actions["sim:5"])
        assertEquals(
            mapOf("sim:5" to CallAction.SILENT, "sim:1" to CallAction.TONE),
            store.lists.value.first { it.id == local.id }.actions,
        )
    }

    // ---- Corrupt index preservation (SpamListStore) ----

    private val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)
    private fun store(root: File) = SpamListStore(root, { ok("+12025550143\n") }, { 1_000L })

    @Test fun `corrupt index is preserved before the next save can overwrite it`() {
        val root = folder.newFolder()
        File(root, "lists.json").writeText("broken{")
        val store = store(root).apply { load() }
        assertTrue(store.lists.value.isEmpty())
        assertEquals("broken{", File(root, "lists.json.corrupt").readText())

        store.add(offer)
        // The save replaced lists.json with only the new list, but the
        // corrupt original subscriptions stay recoverable beside it.
        assertEquals("broken{", File(root, "lists.json.corrupt").readText())
        val saved = JSONArray(File(root, "lists.json").readText())
        assertEquals(1, saved.length())
        assertEquals(offer.url, saved.getJSONObject(0).getString("url"))
    }

    @Test fun `index rows dropped as malformed are preserved too`() {
        val root = folder.newFolder()
        val first = store(root).apply { load() }
        first.add(offer)
        val valid = File(root, "lists.json").readText()
        val tampered = JSONArray(valid).put(org.json.JSONObject().put("bogus", 1)).toString()
        File(root, "lists.json").writeText(tampered)

        val reloaded = store(root).apply { load() }
        assertEquals(1, reloaded.lists.value.size)
        assertEquals(tampered, File(root, "lists.json.corrupt").readText())
    }

    // ---- ES958 repair-review regression: provenance, not restoredIds ----

    private fun entry(url: String, id: String? = null, actions: Map<String, String> = emptyMap(), scope: String? = null) =
        org.json.JSONObject().apply {
            id?.let { put("id", it) }
            put("url", url)
            put("termsAcceptedMs", 1_000L)
            put("actions", org.json.JSONObject(actions))
            scope?.let { put("scopeCountries", it) }
        }

    @Test fun `plain restore of an existing list keeps its local actions out of the remap`() {
        val catalog = org.evensteven.phone.spamlist.SpamListCatalog.offers.first()
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(catalog)!!
        store.setAction(local.rule, "sim:5", CallAction.REJECT)
        store.setAction(local.rule, "sim:1", CallAction.TONE)

        // Plain restore of the same list: restoreBackup keeps this
        // phone's own actions by design, so the list is NOT imported
        // provenance even though restoredIds maps the file id onto it.
        val backup = JSONArray().put(entry(catalog.url, id = "file-1", actions = mapOf("sim:5" to "silent")))
        assertTrue(store.restoreBackup(backup, withPrivate = false))
        assertTrue(store.restoredFromFileIds.isEmpty())

        // A swapped/missing proof must not strip or move local choices.
        assertTrue(store.remapSimActionsAfterRestore(emptySet(), mapOf(5 to 2, 1 to 9), emptySet(), false, store.restoredFromFileIds))
        assertEquals(
            mapOf("sim:5" to CallAction.REJECT, "sim:1" to CallAction.TONE),
            store.lists.value.first { it.id == local.id }.actions,
        )
    }

    @Test fun `id-less legacy imported list is remapped by provenance`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val backup = JSONArray().put(entry(offer.url, actions = mapOf("sim:5" to "reject"), scope = ""))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        val imported = store.lists.value.single()
        assertEquals(setOf(imported.id), store.restoredFromFileIds)

        assertTrue(store.remapSimActionsAfterRestore(emptySet(), mapOf(5 to 2), emptySet(), true, store.restoredFromFileIds))
        assertEquals(mapOf("sim:2" to CallAction.REJECT), store.lists.value.single().actions)
    }

    @Test fun `declared scope survives a protected backup round trip`() {
        val scoped = offer.copy(scopeCountries = setOf("US", "CA"))
        val root = folder.newFolder()
        val first = store(root).apply { load() }
        first.add(scoped)
        val backup = first.exportBackup(includePrivate = true)
        assertEquals(setOf("US", "CA"), backup.getJSONObject(0).getString("scopeCountries").split(',').toSet())

        val second = store(folder.newFolder()).apply { load() }
        assertTrue(second.restoreBackup(backup, withPrivate = true))
        val restored = second.lists.value.single()
        assertEquals(setOf("US", "CA"), restored.scopeCountries)
        assertEquals(null, restored.error)
    }

    @Test fun `legacy non-catalog entry without declared scope is held for re-review`() {
        var downloads = 0
        val root = folder.newFolder()
        val store = SpamListStore(root, { downloads++; ok("+12025550143\n") }, { 1_000L }).apply { load() }
        val backup = JSONArray().put(
            entry(offer.url, id = "legacy-1").put("countryCode", "1"),
        )
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        val restored = store.lists.value.single()
        assertEquals(org.evensteven.phone.spamlist.SpamListError.NEEDS_REVIEW, restored.error)

        store.refreshMissing()
        store.refresh(restored.id, userAsked = true)
        assertEquals(0, downloads)
    }

    @Test fun `legacy catalog entry without declared scope reconstructs from the catalog`() {
        val catalog = org.evensteven.phone.spamlist.SpamListCatalog.offers.first()
        val store = store(folder.newFolder()).apply { load() }
        val backup = JSONArray().put(entry(catalog.url, id = "legacy-2"))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        val restored = store.lists.value.single()
        assertEquals(catalog.scopeCountries, restored.scopeCountries)
        assertEquals(null, restored.error)
    }

    // ---- ES958 scope regressions: catalog authority + hold survival ----

    @Test fun `catalog scope is authoritative over any file scope`() {
        val chile = org.evensteven.phone.spamlist.SpamListCatalog.offers.first { it.scopeCountries == setOf("CL") }
        for (fileScope in listOf("", "US")) {
            val store = store(folder.newFolder()).apply { load() }
            val backup = JSONArray().put(entry(chile.url, id = "x", scope = fileScope))
            assertTrue(store.restoreBackup(backup, withPrivate = true))
            val restored = store.lists.value.single()
            assertEquals(chile.scopeCountries, restored.scopeCountries)
            assertEquals(null, restored.error)
        }
    }

    @Test fun `held list stays held across an export restore cycle`() {
        val first = store(folder.newFolder()).apply { load() }
        val legacy = JSONArray().put(entry(offer.url, id = "legacy-held"))
        assertTrue(first.restoreBackup(legacy, withPrivate = true))
        assertEquals(org.evensteven.phone.spamlist.SpamListError.NEEDS_REVIEW, first.lists.value.single().error)

        val exported = first.exportBackup(includePrivate = true)
        assertTrue(exported.getJSONObject(0).optBoolean("needsReview"))

        var downloads = 0
        val second = SpamListStore(folder.newFolder(), { downloads++; ok("+12025550143\n") }, { 1_000L }).apply { load() }
        assertTrue(second.restoreBackup(exported, withPrivate = true))
        val restored = second.lists.value.single()
        assertEquals(org.evensteven.phone.spamlist.SpamListError.NEEDS_REVIEW, restored.error)
        second.refreshMissing()
        second.refresh(restored.id, userAsked = true)
        assertEquals(0, downloads)
    }

    @Test fun `malformed or blank scope declarations are held, declared worldwide is not`() {
        for (bad in listOf<Any>(123, "   ", "USA", "us")) {
            val store = store(folder.newFolder()).apply { load() }
            val e = entry(offer.url, id = "bad-scope")
            e.put("scopeCountries", bad)
            assertTrue(store.restoreBackup(JSONArray().put(e), withPrivate = true))
            assertEquals("$bad", org.evensteven.phone.spamlist.SpamListError.NEEDS_REVIEW, store.lists.value.single().error)
        }
        val store = store(folder.newFolder()).apply { load() }
        assertTrue(store.restoreBackup(JSONArray().put(entry(offer.url, id = "worldwide", scope = "")), withPrivate = true))
        val restored = store.lists.value.single()
        assertEquals(emptySet<String>(), restored.scopeCountries)
        assertEquals(null, restored.error)
    }

    // ---- ES958 scope-change invariant: stale copies never match ----

    @Test fun `scope change on import invalidates the downloaded copy, also after restart`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        assertTrue(store.find("+12025550143", "1").isNotEmpty())

        // Same URL, protected import now declaring CL-only scope: the
        // copy downloaded worldwide must not keep matching US numbers.
        val backup = JSONArray().put(entry(offer.url, id = "file-1", scope = "CL"))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        val after = store.lists.value.single()
        assertEquals(setOf("CL"), after.scopeCountries)
        assertTrue(!after.hasCopy)
        assertTrue(store.find("+12025550143", "1").isEmpty())
        assertTrue(!java.io.File(root, "${local.id}.txt").exists())

        val reloaded = store(root).apply { load() }
        assertEquals(setOf("CL"), reloaded.lists.value.single().scopeCountries)
        assertTrue(reloaded.find("+12025550143", "1").isEmpty())
    }

    @Test fun `scope change clears download state so no conditional request can resurrect the old copy`() {
        val root = folder.newFolder()
        val store = SpamListStore(root, { SpamListResponse(200, "+12025550143\n".toByteArray(), "\"v1\"", "Mon, 01 Jan 2024 00:00:00 GMT") }, { 1_000L }).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        val downloaded = store.lists.value.single()
        assertEquals("\"v1\"", downloaded.etag)
        assertEquals(1, downloaded.count)

        val backup = JSONArray().put(entry(offer.url, id = "file-1", scope = "US"))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        val after = store.lists.value.single()
        assertEquals(setOf("US"), after.scopeCountries)
        assertEquals(0, after.count)
        assertEquals(0L, after.coveredCount)
        assertEquals(null, after.etag)
        assertEquals(null, after.lastModified)
        assertEquals(0L, after.updatedMs)
        assertTrue(!after.hasCopy)

        // And a fresh refresh installs again under the new scope.
        store.refresh(local.id)
        assertTrue(store.lists.value.single().hasCopy)
        assertTrue(store.find("+12025550143", "1").isNotEmpty())
    }

    @Test fun `undeletable orphan copy cannot resurrect out-of-scope numbers after restart`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        assertTrue(store.find("+12025550143", "1").isNotEmpty())
        // Replace the copy file with a non-empty directory: delete()
        // fails, truncation fails, and the reload read must fail too.
        val copyFile = java.io.File(root, "${local.id}.txt")
        assertTrue(copyFile.delete())
        assertTrue(copyFile.mkdir())
        java.io.File(copyFile, "inner").writeText("orphan")

        val backup = JSONArray().put(entry(offer.url, id = "file-1", scope = "CL"))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        assertTrue(store.find("+12025550143", "1").isEmpty())

        val reloaded = store(root).apply { load() }
        assertEquals(setOf("CL"), reloaded.lists.value.single().scopeCountries)
        assertTrue(!reloaded.lists.value.single().hasCopy)
        assertTrue(reloaded.find("+12025550143", "1").isEmpty())
    }

    @Test fun `scope change drops a held review and aborts an in-flight refresh`() {
        var body = "+12025550143\n+12025550144\n+12025550145\n"
        var midFetchRestore: (() -> Unit)? = null
        val root = folder.newFolder()
        val store = SpamListStore(root, {
            midFetchRestore?.invoke()
            midFetchRestore = null
            ok(body)
        }, { 1_000L }).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        assertEquals(3, store.lists.value.single().count)

        // Shrunken user-asked download: held for review under old scope.
        body = "+12025550143\n"
        store.refresh(local.id, userAsked = true)
        val held = store.pendingReview.value
        assertEquals(local.id, held?.listId)

        // Scope-changing import: held review must not survive it.
        val scopeBackup = JSONArray().put(entry(offer.url, id = "file-1", scope = "CL"))
        assertTrue(store.restoreBackup(scopeBackup, withPrivate = true))
        assertEquals(null, store.pendingReview.value)
        assertTrue(!store.confirmReview(held!!))
        assertTrue(store.find("+12025550143", "1").isEmpty())

        // In-flight: a refresh fetching under the old scope whose fetch
        // races a scope-changing restore must not commit its body.
        val root2 = folder.newFolder()
        var body2 = "+12025550143\n"
        var raceRestore: (() -> Unit)? = null
        val store2 = SpamListStore(root2, {
            raceRestore?.invoke()
            raceRestore = null
            ok(body2)
        }, { 1_000L }).apply { load() }
        val local2 = store2.add(offer)!!
        raceRestore = {
            assertTrue(store2.restoreBackup(scopeBackup, withPrivate = true))
        }
        store2.refresh(local2.id)
        assertEquals(setOf("CL"), store2.lists.value.single().scopeCountries)
        assertTrue(!store2.lists.value.single().hasCopy)
        assertTrue(store2.find("+12025550143", "1").isEmpty())
    }

    @Test fun `readable orphan copy cannot resurrect after restart, valid copy still loads`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        val originalBytes = java.io.File(root, "${local.id}.txt").readText()
        assertTrue(store.find("+12025550143", "1").isNotEmpty())

        // Scope-changing import invalidates the copy...
        val backup = JSONArray().put(entry(offer.url, id = "file-1", scope = "CL"))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        assertTrue(store.find("+12025550143", "1").isEmpty())
        // ...then the old bytes reappear as a perfectly readable orphan
        // (failed delete, or restored by hand): reload must not trust it.
        java.io.File(root, "${local.id}.txt").writeText(originalBytes)
        val reloaded = store(root).apply { load() }
        assertEquals(setOf("CL"), reloaded.lists.value.single().scopeCountries)
        assertTrue(!reloaded.lists.value.single().hasCopy)
        assertTrue(reloaded.find("+12025550143", "1").isEmpty())

        // A copy stamped with the current scope still loads after restart.
        val root2 = folder.newFolder()
        val store2 = store(root2).apply { load() }
        val local2 = store2.add(offer)!!
        store2.refresh(local2.id)
        val unchanged = JSONArray().put(entry(offer.url, id = "file-1", scope = ""))
        assertTrue(store2.restoreBackup(unchanged, withPrivate = true))
        val reloaded2 = store(root2).apply { load() }
        assertTrue(reloaded2.lists.value.single().hasCopy)
        assertTrue(reloaded2.find("+12025550143", "1").isNotEmpty())
    }

    @Test fun `restoring the same file twice remaps once, not twice`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        store.setAction(local.rule, "sim:5", CallAction.REJECT)
        val backup = JSONArray().put(entry(offer.url, id = "file-1", actions = mapOf("sim:5" to "reject"), scope = ""))
        repeat(2) {
            assertTrue(store.restoreBackup(backup, withPrivate = true))
            assertTrue(
                store.remapSimActionsAfterRestore(
                    emptySet(), mapOf(5 to 2), emptySet(), true, store.restoredFromFileIds,
                ),
            )
        }
        assertEquals(
            mapOf("sim:2" to CallAction.REJECT),
            store.lists.value.single().actions,
        )
    }

    @Test fun `legacy unstamped index revalidates its copy under the current scope`() {
        val root = folder.newFolder()
        var body = "+12025550143\n+573001234567\n"
        val first = SpamListStore(root, { ok(body) }, { 1_000L }).apply { load() }
        val local = first.add(offer)!!
        first.refresh(local.id)
        assertTrue(first.find("+573001234567", "1").isNotEmpty())

        // Simulate the previous schema: no copyScope/copyInvalidated keys
        // at all, scope declared US in the index. Valid US rows must keep
        // matching offline; the CO row must not survive validation.
        val indexFile = java.io.File(root, "lists.json")
        val legacy = JSONArray(indexFile.readText())
        legacy.getJSONObject(0).apply { remove("copyScope"); remove("copyInvalidated"); put("scopeCountries", "US") }
        indexFile.writeText(legacy.toString())

        val upgraded = SpamListStore(root, { ok(body) }, { 1_000L }).apply { load() }
        assertTrue(upgraded.lists.value.single().hasCopy)
        assertTrue(upgraded.find("+12025550143", "1").isNotEmpty())
        assertTrue(upgraded.find("+573001234567", "1").isEmpty())

        // The persisted copy bytes themselves are the validated subset:
        // the stamp earned on load certifies what is on disk, so the
        // out-of-scope row is gone from the file, not just filtered live.
        assertTrue(!java.io.File(root, "${local.id}.txt").readText().contains("573001234567"))

        // Second restart: the validated copy earns its stamp on save.
        upgraded.setBlock(local.id, true)
        val again = SpamListStore(root, { ok(body) }, { 1_000L }).apply { load() }
        assertTrue(again.lists.value.single().hasCopy)
        assertTrue(again.find("+12025550143", "1").isNotEmpty())
        assertTrue(again.find("+573001234567", "1").isEmpty())
    }

    @Test fun `legacy unstamped copy with only out-of-scope rows loads no numbers`() {
        val root = folder.newFolder()
        val first = SpamListStore(root, { ok("+573001234567\n") }, { 1_000L }).apply { load() }
        val local = first.add(offer)!!
        first.refresh(local.id)
        val indexFile = java.io.File(root, "lists.json")
        val legacy = JSONArray(indexFile.readText())
        legacy.getJSONObject(0).apply { remove("copyScope"); remove("copyInvalidated"); put("scopeCountries", "US") }
        indexFile.writeText(legacy.toString())

        val upgraded = SpamListStore(root, { ok("+573001234567\n") }, { 1_000L }).apply { load() }
        assertTrue(upgraded.find("+573001234567", "1").isEmpty())
        assertTrue(!upgraded.lists.value.single().hasCopy)
    }

    @Test fun `invalidated marker in the index is distinct from a legacy missing stamp`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        val originalBytes = java.io.File(root, "${local.id}.txt").readText()

        val backup = JSONArray().put(entry(offer.url, id = "file-1", scope = "CL"))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        val saved = JSONArray(java.io.File(root, "lists.json").readText()).getJSONObject(0)
        assertTrue(saved.optBoolean("copyInvalidated"))
        assertTrue(!saved.has("copyScope"))

        java.io.File(root, "${local.id}.txt").writeText(originalBytes)
        val reloaded = store(root).apply { load() }
        assertTrue(reloaded.find("+12025550143", "1").isEmpty())
    }

    @Test fun `protected restore keeps locally-kept SIM-off rows out of the remap`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        // This phone's own choice: SIM at sub 7 stays off. The file does
        // not name it, so restoreBackup keeps it by design.
        store.setAction(local.rule, "sim:7", CallAction.OFF)

        val backup = JSONArray().put(
            entry(offer.url, id = "file-1", actions = mapOf("sim:5" to "reject"), scope = ""),
        )
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        assertEquals(
            mapOf("sim:5" to CallAction.REJECT, "sim:7" to CallAction.OFF),
            store.lists.value.single().actions,
        )

        // Only the file's sim:5 row follows the proof; the kept local
        // sim:7 OFF row is byte-identical afterwards.
        assertTrue(
            store.remapSimActionsAfterRestore(
                emptySet(), mapOf(5 to 2), emptySet(), true,
                store.restoredFromFileIds, store.restoredFileActionLines,
            ),
        )
        assertEquals(
            mapOf("sim:2" to CallAction.REJECT, "sim:7" to CallAction.OFF),
            store.lists.value.single().actions,
        )
    }

    @Test fun `unchanged scope keeps the downloaded copy`() {
        val root = folder.newFolder()
        val store = store(root).apply { load() }
        val local = store.add(offer)!!
        store.refresh(local.id)
        assertTrue(store.find("+12025550143", "1").isNotEmpty())

        val backup = JSONArray().put(entry(offer.url, id = "file-1", scope = ""))
        assertTrue(store.restoreBackup(backup, withPrivate = true))
        assertTrue(store.lists.value.single().hasCopy)
        assertTrue(store.find("+12025550143", "1").isNotEmpty())
    }
}
