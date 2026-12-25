package org.evensteven.phone.spamlist

import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.text.Charsets
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.SpamList
import org.evensteven.phone.screening.SpamListParse
import org.evensteven.phone.screening.SpamListParser
import org.evensteven.phone.screening.SpamListProblem
import org.evensteven.phone.screening.SpamListValidation
import org.json.JSONArray
import org.json.JSONObject

/** Why the last refresh kept the older copy. The name is stored. */
internal enum class SpamListError { NETWORK, SERVER, TOO_LARGE, NOT_A_LIST, INCOMPLETE, SHRANK, GREW, UNSUPPORTED_COUNTRY, SAVE_FAILED, NEEDS_REVIEW }

/** A declared scope token: one ISO alpha-2 country code. Anything else is malformed, not a scope. */
private val SCOPE_TOKEN = Regex("[A-Z]{2}")

/** Size and format errors: the same download would fail the same way at every app start. Disk errors are not. */
private val FAILS_AGAIN = setOf(
    SpamListError.TOO_LARGE, SpamListError.NOT_A_LIST, SpamListError.SHRANK, SpamListError.GREW,
    SpamListError.UNSUPPORTED_COUNTRY, SpamListError.INCOMPLETE, SpamListError.NEEDS_REVIEW,
)

internal data class SubscribedSpamList(
    val id: String,
    val offer: SpamListOffer,
    val termsAcceptedMs: Long,
    /** What the user chose per line, by ring-settings key or [ScreeningActions.ALL_LINES]. */
    val actions: Map<String, CallAction> = emptyMap(),
    val count: Int = 0,
    val updatedMs: Long = 0,
    val etag: String? = null,
    val lastModified: String? = null,
    val error: SpamListError? = null,
    /** Declared coverage scope (ISO), persisted; empty = verifiable-international only. */
    val scopeCountries: Set<String> = emptySet(),
    /** Rows the last installed snapshot left out as unreadable. */
    val skipped: Int = 0,
    /** Numbers the last installed snapshot matches ([SpamList.coveredCount]); over [count] when it holds ranges, 0 if unknown. */
    val coveredCount: Long = 0,
    /** False while this phone has no readable copy, so no caller is matched. Not stored. */
    val hasCopy: Boolean = true,
    /**
     * The scope the downloaded copy was validated under, stamped at
     * install time and persisted in the index. Reloads trust a copy
     * only when this equals [scopeCountries]: a stale or orphaned copy
     * file left behind by a failed invalidation can never resurrect
     * numbers under a scope they were not validated for. Null = no
     * stamp (pre-stamp index, or invalidated): the copy is not trusted
     * and the list re-downloads under its current scope.
     */
    val copyScope: Set<String>? = null,
    /**
     * Persisted marker that the copy was deliberately invalidated (scope
     * change). Distinct from a legacy index that simply has no stamp:
     * legacy copies are re-validated under the current scope on load,
     * invalidated copies are never trusted again under any bytes.
     */
    val copyInvalidated: Boolean = false,
) {
    val rule: CallRule get() = CallRule.spamList(id)

    /** What a caller on this list gets on a line without a choice of its own. */
    val actionOnAllLines: CallAction get() = actions[ScreeningActions.ALL_LINES] ?: rule.defaultAction

    val block: Boolean get() = actionOnAllLines == CallAction.REJECT
}

/** A validated but not yet installed snapshot for a new list (#958). */
internal data class PendingAdd(
    val offer: SpamListOffer,
    val snapshot: SpamList,
    val validCount: Int,
    val rejectedCount: Int,
    val duplicateCount: Int,
    val etag: String?,
    val lastModified: String?,
)

/**
 * A refresh the size guard kept back, held for the user's review (#958 ATTEST22):
 * the reviewed warning shows THIS download, and only an explicit acceptance of
 * this very download installs it. [contentHash] binds the acceptance to the
 * actual download bytes that were reviewed; [turn] is the refresh turn that
 * fetched them, so a download fetched later cannot ride on this warning.
 */
internal data class PendingReview(
    val listId: String,
    val name: String,
    val snapshot: SpamList,
    val contentHash: String,
    val turn: Int,
    val beforeCount: Int,
    val beforeCovered: Long,
    val rejectedCount: Int,
    val etag: String?,
    val lastModified: String?,
    val tripped: SpamListError,
)

/** Outcome of [SpamListStore.beginAdd]: exactly one install path, never partial. */
internal sealed interface AddOutcome {
    data class Installed(val list: SubscribedSpamList) : AddOutcome
    data class NeedsChoice(val pending: PendingAdd) : AddOutcome
    data class Refused(val error: SpamListError) : AddOutcome
    data class RefusedByRule(val refusal: SpamListRefusal) : AddOutcome
    /** Another download is still running; the screen disables Accept meanwhile. */
    data object Busy : AddOutcome
}

/** Why an accepted list cannot be added. */
internal enum class SpamListRefusal { DUPLICATE, FULL }

internal class SpamListResponse(val code: Int, val body: ByteArray?, val etag: String?, val lastModified: String?)

internal class TooLargeException : IOException()

/**
 * The user's lists: their settings, the last good copy of each and the lookup.
 * Network and disk work is blocking, so callers use a background thread;
 * [find] only reads memory. Before the copies are loaded nothing matches.
 */
internal class SpamListStore(
    private val dir: File,
    private val fetch: (SubscribedSpamList) -> SpamListResponse = ::download,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val downloadLimitMs: Long = DOWNLOAD_LIMIT_MS,
    private val syncData: (FileOutputStream) -> Unit = { it.channel.force(false) },
) {
    private val _lists = MutableStateFlow<List<SubscribedSpamList>>(emptyList())
    val lists: StateFlow<List<SubscribedSpamList>> = _lists.asStateFlow()

    private val _pendingAdd = MutableStateFlow<PendingAdd?>(null)
    val pendingAdd: StateFlow<PendingAdd?> = _pendingAdd.asStateFlow()

    private val _pendingReview = MutableStateFlow<PendingReview?>(null)
    /** A guarded refresh held for review: shown to the user before anything is installed. */
    val pendingReview: StateFlow<PendingReview?> = _pendingReview.asStateFlow()

    private val _addError = MutableStateFlow<SpamListError?>(null)
    val addError: StateFlow<SpamListError?> = _addError.asStateFlow()

    /** True while [beginAdd] downloads, so the screen can say so. */
    private val _adding = MutableStateFlow(false)
    val adding: StateFlow<Boolean> = _adding.asStateFlow()

    private val _addRefusal = MutableStateFlow<SpamListRefusal?>(null)
    /** A rule that applied only once the download had finished. */
    val addRefusal: StateFlow<SpamListRefusal?> = _addRefusal.asStateFlow()

    private val _saveFailed = MutableStateFlow(false)
    /** The last write of the saved lists failed, so that change was not made. */
    val saveFailed: StateFlow<Boolean> = _saveFailed.asStateFlow()

    /** Latest refresh started per list: an older download that finishes late is dropped. */
    private val refreshes = ConcurrentHashMap<String, Int>()

    @Volatile
    private var numbers: Map<String, SpamList> = emptyMap()

    /** ES-SMS23 read-only accessor (shared by main and proof source sets; owner-A single-writer hunk flagged). */
    internal val loadedNumbers: Map<String, SpamList> get() = numbers

    /**
     * ES-PEI23 obs3 privacy: load health, readable at fetch time. READY is the
     * only state that permits a lookup GET; NOT_READY/LOADING/DEGRADED all
     * fail closed. A degraded reload keeps the last-good snapshot (local
     * matching stays protected) while the lookup stays closed.
     */
    enum class Health { NOT_READY, LOADING, READY, DEGRADED }

    private val storeLock = java.util.concurrent.locks.ReentrantLock()
    private val completed = storeLock.newCondition()
    @Volatile
    private var healthState = Health.NOT_READY

    fun health(): Health = healthState
    fun isReady(): Boolean = healthState == Health.READY

    /**
     * ES-PEI23 carry: cold-convergence hook set by the SMS delivery runtime so a
     * pending first arrival during load converges once the copies are loaded.
     * Fires exactly once per load transition, AFTER the store lock is released
     * (snapshot published and health committed first, signal outside the lock,
     * then the hook outside the lock) so subscriber callbacks doing SMS
     * provider I/O never run under storeLock; reentrancy-safe if the callback
     * re-enters the store. Overlapping loads are serialized by [storeLock], so
     * one load() call yields exactly one transition and one hook fire.
     */
    var onLoaded: (() -> Unit)? = null

    /**
     * ES-PEI23 carry (corrected): per-LIST-COPY readiness keyed by list-copy id
     * with LAST-GOOD semantics. The store holds list copies only - no SIM
     * inventory, no telephony; SMS owns the SIM dimension (binding/action
     * inheritance). A copy whose refresh failed but still holds last-good data
     * counts available-for-local-matching true; an unreadable/degraded copy
     * answers false. Independent of global health: the zero-GET remote gate
     * stays global-health (DEGRADED => zero GET unchanged); local matching is
     * per-copy.
     */
    fun listCopyReady(listId: String): Boolean {
        storeLock.lock()
        try {
            val list = _lists.value.find { it.id == listId } ?: return false
            // ready-for-local-matching: readable copy OR last-good numbers
            // restored from the previous snapshot while this copy is missing/
            // unreadable (refresh-failed-but-last-good counts available).
            return list.hasCopy || numbers.containsKey(listId)
        } finally {
            storeLock.unlock()
        }
    }
    private fun needsLoad(): Boolean = healthState == Health.NOT_READY || healthState == Health.LOADING

    private var lastRowsDropped = false

    /**
     * ES-PEI23 independent integration: recompute global health from current
     * per-copy unresolved causes after repair/remove mutations. The remote-GET
     * gate recovers remote-allowed ONLY after ALL unresolved causes clear; a
     * remaining corrupt sibling keeps remote closed while healthy copies match
     * locally (per-copy readiness unchanged). Signal inside the lock.
     */
    private fun recomputeHealth() {
        storeLock.lock()
        try {
            val bad = _lists.value.any { !it.hasCopy && it.error != SpamListError.NEEDS_REVIEW && !it.copyInvalidated }
            healthState = if (bad || lastRowsDropped) Health.DEGRADED else Health.READY
            completed.signalAll()
        } finally {
            storeLock.unlock()
        }
    }

    /**
     * ES-PEI23 obs3 per-state wait: READY answers true immediately even at
     * zero wait; DEGRADED / NOT_READY / LOADING answer false; a positive
     * timeout waits on the completion signal (no busy-spin) and rechecks,
     * bounded end-to-end including lock acquisition, never past the deadline.
     */
    fun awaitLoaded(timeoutMs: Long): Boolean {
        when (healthState) {
            Health.READY -> return true
            Health.DEGRADED -> return false
            else -> Unit
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        var remaining = deadline - System.nanoTime()
        if (remaining <= 0) return false
        if (!storeLock.tryLock(remaining, TimeUnit.NANOSECONDS)) return false
        try {
            while (true) {
                if (healthState == Health.READY) return true
                if (healthState == Health.DEGRADED) return false
                remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                completed.await(remaining, TimeUnit.NANOSECONDS)
            }
        } finally {
            storeLock.unlock()
        }
    }

    /**
     * ES-PEI23 obs3 privacy reload: one load generation under the store's own
     * lock - LOADING, the serialized readSaved publication, then READY only
     * for a healthy commit or DEGRADED keeping the last-good snapshot, all
     * inside the critical section so health and the published lists can never
     * desync across a concurrent reload or mutation. A degraded or failed
     * load stays not-ready for the lookup (fail-closed zero GET) until a
     * healthy reload; local last-good matching stays intact either way.
     */
    fun load() {
        storeLock.lock()
        try {
            healthState = Health.LOADING
            val ok = runCatching { readSaved() }.getOrDefault(false)
            healthState = if (ok) Health.READY else Health.DEGRADED
            completed.signalAll()
        } finally {
            storeLock.unlock()
        }
        // Snapshot published, health committed and waiters signalled inside the
        // critical section; only the cold-convergence hook fires outside the
        // lock so SMS provider I/O never runs under storeLock (reentrancy-safe).
        onLoaded?.invoke()
    }

    private fun readSaved(): Boolean {
        storeLock.lock()
        try {
        val indexFile = index()
        if (!indexFile.exists()) {
            // Genuinely fresh phone, no subscriptions: legitimately valid empty.
            if (_lists.value.isEmpty() && numbers.isEmpty()) {
                numbers = emptyMap()
                _lists.value = emptyList()
                return true
            }
            // Missing index after known-good: keep the last-good snapshot
            // (local filtering stays protected) and fail closed for the lookup.
            return false
        }
        val saved = runCatching { JSONArray(indexFile.readText()) }.getOrNull()
        if (saved == null) {
            // ES958 repair: a corrupt index used to load as empty and the
            // next save() then overwrote the only copy of every saved
            // subscription. Preserve the bytes first (best effort) so
            // the subscriptions stay recoverable from lists.json.corrupt.
            // ES-PEI23 obs3 privacy: corruption keeps the last-good snapshot
            // and fails the lookup closed until a healthy load retries it open.
            preserveCorruptIndex()
            return false
        }
        val lists = (0 until saved.length()).mapNotNull { runCatching { fromJson(saved.getJSONObject(it)) }.getOrNull() }
        // Rows dropped as malformed would vanish from the index at the
        // next save; keep the original bytes beside it the same way.
        // ES-PEI23 obs3 privacy: dropped rows block the lookup (broken entry
        // visible, repairable) but never block healthy siblings.
        if (lists.size != saved.length()) preserveCorruptIndex()
        val legacyStampable = mutableSetOf<String>()
        val oldNumbers = numbers
        val newNumbers = mutableMapOf<String, SpamList>()
        val brokenLists = mutableListOf<String>() // lookup-blocking per-list failures
        val pendingLists = mutableListOf<String>() // expected re-downloads: never block healthy
        val rowsDropped = lists.size != saved.length()
        val mappedLists = lists.map { list ->
            val text = runCatching { copyOf(list.id).readText() }.getOrNull()
            if (text == null) {
                // missing or unreadable copy: unresolved local status blocks
                // the lookup, but healthy siblings still publish and match.
                // A held needs-review list waits for its review and never
                // blocks healthy siblings.
                if (list.error == SpamListError.NEEDS_REVIEW) pendingLists += list.id
                else brokenLists += list.id
                list.copy(hasCopy = false)
            } else {
                // ES958 repair review: three copy states. Stamped copies are
                // trusted only under the scope they were stamped with. A
                // legacy index (no stamp field at all, from before stamps
                // existed) has its copy re-validated under the current scope
                // — valid rows keep matching, out-of-scope rows never do —
                // instead of dropping every existing subscription on upgrade.
                // An explicitly invalidated copy is never trusted, whatever
                // bytes are on disk; it waits for its re-download and never
                // blocks healthy siblings (distinct from corrupt/missing).
                val parsed = when {
                    list.copyInvalidated -> { pendingLists += list.id; null }
                    list.copyScope != null ->
                        if (list.copyScope == list.scopeCountries) {
                            (SpamListParser.parse(text, null) as? SpamListParse.Ok)?.list
                                ?: run { brokenLists += list.id; null }
                        } else {
                            brokenLists += list.id
                            null
                        }
                    else -> (SpamListParser.parseValidated(text, list.scopeCountries, list.offer.countryCode)
                        as? SpamListValidation.Accepted)?.valid?.also { valid ->
                        // The stamp must certify the bytes on disk, not just
                        // the in-memory subset: rewrite the copy with exactly
                        // the validated rows first. If the rewrite fails, no
                        // stamp — the next load simply re-validates.
                        if (runCatching { replace(copyOf(list.id), valid.toText()) }.isSuccess) {
                            legacyStampable += list.id
                        }
                    } ?: run { brokenLists += list.id; null }
                }
                if (parsed != null) newNumbers[list.id] = parsed
                list.copy(
                    hasCopy = parsed != null,
                    coveredCount = parsed?.coveredCount ?: list.coveredCount,
                    copyScope = if (list.id in legacyStampable) list.scopeCountries else list.copyScope,
                )
            }
        }
        // ES-PEI23 obs3 privacy: per-list health - healthy lists publish and
        // match even when a sibling is broken; a broken list keeps its
        // last-good numbers entry (local filtering stays protected) while the
        // lookup fails closed until repaired. copyInvalidated and held
        // needs-review entries wait for their re-download/review and never
        // block healthy siblings.
        brokenLists.forEach { id -> oldNumbers[id]?.let { newNumbers[id] = it } }
        val newLists = mappedLists
        numbers = newNumbers
        _lists.value = newLists
        val blocked = brokenLists.isNotEmpty() || rowsDropped
        lastRowsDropped = rowsDropped
        return !blocked
        } finally {
            storeLock.unlock()
        }
    }

    /**
     * Downloads the lists that have no copy here: lost from disk, or just restored from a backup.
     * A list whose last download failed on size or format is left to the daily job.
     */
    fun refreshMissing() = _lists.value.filterNot { it.hasCopy || it.error in FAILS_AGAIN }.forEach { refresh(it.id) }

    /**
     * For the settings backup: which lists and what the user chose, never the numbers.
     * An address the user typed may hold an access key, so only [includePrivate] takes it,
     * like the other secrets that need a passphrase.
     */
    fun exportBackup(includePrivate: Boolean): JSONArray {
    val need = run { storeLock.lock(); try { needsLoad() } finally { storeLock.unlock() } }
    if (need) load()
            storeLock.lock()
            try {
        return JSONArray(_lists.value.filter { includePrivate || !isPrivate(it.offer.url) }.map {
            JSONObject()
                .put("id", it.id).put("offOnSim", it.actions.isOffOnSim())
                .put("url", it.offer.url).putOpt("countryCode", it.offer.countryCode)
                .put("termsAcceptedMs", it.termsAcceptedMs).put("block", it.block)
                // A SIM handle names the SIM card, so it is left out of a readable file, as for the other rules.
                .put("actions", actionsJson(it.actions.filterKeys { line -> includePrivate || !isSimHandle(line) }))
                // ES958 repair: the declared geographic scope travels with
                // the subscription; without it a list whose source has
                // since left the catalog would restore worldwide.
                .put("scopeCountries", it.scopeCountries.joinToString(","))
                // A held list (scope never declared, source retired) exports
                // its hold explicitly, so the next restore re-holds it
                // instead of reading the empty scope as worldwide.
                .apply { if (it.error == SpamListError.NEEDS_REVIEW) put("needsReview", true) }
                .put("count", it.count).put("coveredCount", it.coveredCount)
        })
            } finally {
                storeLock.unlock()
            }
    }

    fun canRestoreBackup(saved: JSONArray): Boolean =
        (0 until saved.length()).all { saved.optJSONObject(it)?.opt("url") is String }

    /** Puts the lists as they are now back, copies included. */
    fun checkpoint(): () -> Unit {
    val need = run { storeLock.lock(); try { needsLoad() } finally { storeLock.unlock() } }
    if (need) load()
            storeLock.lock()
            try {
        val lists = _lists.value
        val copies = numbers
        return {
            storeLock.lock()
            try {
                numbers = copies
                copies.forEach { (id, list) -> runCatching { replace(copyOf(id), list.toText()) } }
                // Best effort: [saveFailed] tells the user when this write fails too.
                runCatching { save(lists) }
            } finally {
                storeLock.unlock()
            }
        }
            } finally {
                storeLock.unlock()
            }
    }

    /**
     * Makes the lists match a backup; [refreshMissing] then downloads the new ones. A file
     * without a passphrase carries no typed addresses and is not authenticated: with
     * [withPrivate] false such entries are ignored, no list this phone has is removed and
     * a list that is new to this phone neither refuses nor silences a call. A list this phone
     * already has keeps its own choices, so restoring the same file again changes nothing. A list new
     * to this phone whose entry carries no terms acceptance is left out: it would be downloaded without one.
     * False when nothing could be written.
     */
    fun restoreBackup(saved: JSONArray, withPrivate: Boolean): Boolean {
    val need = run { storeLock.lock(); try { needsLoad() } finally { storeLock.unlock() } }
    if (need) load()
            storeLock.lock()
            try {
        val before = _lists.value
        // ES958 repair review: provenance for the post-restore SIM
        // remap. A list's actions count as imported only when they
        // actually came from the file: a plain restore of a list this
        // phone already has keeps the phone's own actions (below), so
        // those must never be remapped by the file's proof map. Lists
        // restored from id-less legacy entries are imported too, even
        // though restoredIds cannot name them.
        val fromFileUrls = mutableSetOf<String>()
        val fromFileLinesByUrl = mutableMapOf<String, Set<String>>()
        val restored = (0 until saved.length()).mapNotNull { i ->
            val o = saved.getJSONObject(i)
            val url = o.getString("url")
            val code = if (o.has("countryCode")) o.getString("countryCode") else null
            val offer = SpamListCatalog.offers.firstOrNull { it.url == url }
                ?: SpamListCatalog.fromAddress(url, code)?.takeIf { withPrivate }
                ?: return@mapNotNull null
            val accepted = o.optLong("termsAcceptedMs")
            val own = before.firstOrNull { it.offer.url == offer.url }
            val chosen = if (own != null && !withPrivate) own.actions else restoredActions(o, own?.actions.orEmpty())
            val fromFile = own == null || withPrivate
            if (fromFile) {
                fromFileUrls += offer.url
                // Per-row provenance: rows this phone kept locally inside
                // restoredActions (its own SIM-off choices the file does
                // not name) are not file rows and must never be remapped.
                fromFileLinesByUrl[offer.url] = readActions(o).keys +
                    if (o.optBoolean("offOnSim")) setOf(ScreeningActions.ALL_LINES) else emptySet()
            }
            // ES958 repair (scope): the current catalog is authoritative
            // for curated sources — a file scope (empty, widened to "US"
            // for a Chile list, anything) never replaces it. For other
            // sources the file's declared scope wins when valid; absent
            // or malformed scope (and an exported hold) restores held
            // for re-review, never silently worldwide. An explicitly
            // declared empty scope is a knowingly worldwide custom list.
            val catalogOffer = SpamListCatalog.offers.firstOrNull { it.url == offer.url }
            val declaredScope = parseDeclaredScope(o)
            val needsReview = catalogOffer == null && (declaredScope == null || o.optBoolean("needsReview"))
            val restoredScope = catalogOffer?.scopeCountries ?: declaredScope
            // This phone's own acceptance stays when the file has none.
            own?.copy(
                actions = chosen,
                termsAcceptedMs = if (accepted > 0) accepted else own.termsAcceptedMs,
                scopeCountries = if (fromFile) restoredScope ?: own.scopeCountries else own.scopeCountries,
                error = if (fromFile && needsReview) {
                    SpamListError.NEEDS_REVIEW
                } else if (fromFile && restoredScope != null) {
                    null
                } else {
                    own.error
                },
            )
                ?: if (accepted <= 0) null else SubscribedSpamList(
                    UUID.randomUUID().toString(), offer, termsAcceptedMs = accepted,
                    actions = chosen.filterValues { withPrivate || it < CallAction.SILENT_NOTIFY },
                    count = o.optInt("count"), coveredCount = o.optLong("coveredCount"),
                    scopeCountries = restoredScope ?: emptySet(),
                    error = if (needsReview) SpamListError.NEEDS_REVIEW else null,
                    hasCopy = false,
                )
        }
        val wanted = restored.distinctBy { it.offer.url }
        val mergedLists = if (withPrivate) {
            wanted.take(MAX_LISTS)
        } else {
            // This phone's lists keep their places; only the room left goes to new ones.
            val ownIds = before.map { it.id }.toSet()
            val added = wanted.filterNot { it.id in ownIds }.take((MAX_LISTS - before.size).coerceAtLeast(0))
            val addedIds = added.map { it.id }.toSet()
            val merged = wanted.filter { it.id in ownIds || it.id in addedIds }
            merged + before.filterNot { own -> merged.any { it.id == own.id } }
        }
        // ES958 repair review: a downloaded copy was validated under the
        // scope the list had when it downloaded. If this restore changes
        // the scope, the old copy can hold numbers the new scope excludes
        // (find/texts matching would keep hitting them, also after a
        // restart). Invalidate those copies BEFORE saving the index, so
        // a kill in between leaves the old index with no copy (safe:
        // re-downloads under the old scope) rather than the new scope
        // with a stale copy. Unchanged scope keeps its copy.
        val scopeChangedIds = mergedLists.mapNotNull { after ->
            before.firstOrNull { it.id == after.id }
                ?.takeIf { it.scopeCountries != after.scopeCountries }?.id
        }.toSet()
        scopeChangedIds.forEach { invalidateCopy(it) }
        // A held review snapshot was fetched under the old scope: it can
        // never be confirmed onto the new one, so drop it with the copy.
        if (_pendingReview.value?.listId in scopeChangedIds) _pendingReview.value = null
        val lists = mergedLists.map { after ->
            // Clear every trace of the invalidated download, not just
            // hasCopy: retaining count/etag/lastModified would let the
            // next refresh send a conditional request for the old copy
            // and accept a 304 forever, leaving the list copy-less.
            if (after.id in scopeChangedIds) {
                after.copy(hasCopy = false, count = 0, coveredCount = 0, etag = null, lastModified = null, updatedMs = 0, skipped = 0, copyScope = null, copyInvalidated = true)
            } else {
                after
            }
        }
        try {
            save(lists)
        } catch (e: IOException) {
            return false
        }
        val ids = lists.map { it.id }.toSet()
        before.filterNot { it.id in ids }.forEach { copyOf(it.id).delete() }
        numbers = numbers.filterKeys { it in ids && it !in scopeChangedIds }
        val idsByUrl = lists.associate { it.offer.url to it.id }
        restoredIds = (0 until saved.length()).mapNotNull { i ->
            val o = saved.getJSONObject(i)
            idsByUrl[o.getString("url")]?.let { here -> o.optString("id").ifEmpty { null }?.to(here) }
        }.toMap()
        restoredFromFileIds = lists.filter { it.offer.url in fromFileUrls }.map { it.id }.toSet()
        restoredFileActionLines = lists.filter { it.offer.url in fromFileUrls }
            .associate { it.id to (fromFileLinesByUrl[it.offer.url] ?: emptySet()) }
        return true
            } finally {
                storeLock.unlock()
            }
    }

    /**
     * Per-list line keys the last restore actually took from the backup
     * file (ES958 repair). Rows of an imported list that are absent
     * here are this phone's own kept choices (e.g. a SIM-off the file
     * did not name) and the SIM remap must leave them byte-identical.
     */
    @Volatile
    var restoredFileActionLines: Map<String, Set<String>> = emptyMap()
        private set

    /**
     * Ids of the lists whose actions the last restore actually took
     * from the backup file (ES958 repair). A plain restore of a list
     * this phone already has keeps the phone's own actions and is not
     * in here; a list restored from an id-less legacy entry is, even
     * though [restoredIds] cannot name it. The SIM remap after a
     * restore touches exactly these lists.
     */
    @Volatile
    var restoredFromFileIds: Set<String> = emptySet()
        private set

    /**
     * ES958 repair: restored per-list actions name SIMs by the file
     * phone's subscription integers (or handles). Rewrites every list's
     * action keys through the same trusted identity proof the Texts
     * alignment uses ([org.evensteven.phone.data.remapSimActionsMap]):
     * proven rows keep or follow their SIM line, unproven rows drop to
     * the list's all-lines choice instead of landing on whichever SIM
     * now holds that integer here. False when nothing could be written.
     */
    fun remapSimActionsAfterRestore(
        trustedSame: Set<Int>,
        subRemap: Map<Int, Int>,
        hereHandles: Set<String>,
        keepSimHandles: Boolean,
        importedListIds: Set<String>,
        fileLinesByList: Map<String, Set<String>> = emptyMap(),
    ): Boolean {
        if (importedListIds.isEmpty()) { storeLock.lock(); try { return true } finally { storeLock.unlock() } }
    val need = run { storeLock.lock(); try { needsLoad() } finally { storeLock.unlock() } }
    if (need) load()
            storeLock.lock()
            try {
        val remapped = _lists.value.map { list ->
            // Local-only lists (not restored from the file) keep their
            // choices byte-identical: the file never carried them, so
            // its proof map says nothing about them. Within an imported
            // list, only rows the file carried are remapped; rows this
            // phone kept locally (its own SIM-off the file did not
            // name) also pass through untouched.
            if (list.id !in importedListIds) {
                list
            } else {
                val actions = org.evensteven.phone.data.remapSimActionsMap(
                    list.actions, trustedSame, subRemap, hereHandles, keepSimHandles,
                    onlyLines = fileLinesByList[list.id],
                )
                if (actions == list.actions) list else list.copy(actions = actions)
            }
        }
        if (remapped == _lists.value) return true
        return try {
            save(remapped)
            true
        } catch (_: IOException) {
            false
        }
            } finally {
                storeLock.unlock()
            }
    }

    /**
     * The last restored file's list ids, each with the id that list has on this phone. Ids are
     * made up per phone, so a choice stored by list id elsewhere has to be moved with this.
     * A list missing here was not restored, or its file is from before ids were saved.
     */
    @Volatile
    var restoredIds: Map<String, String> = emptyMap()
        private set

    /**
     * The choices in the backup entry [o] for a list with the choices [mine] on this phone.
     * The same SIM can have another name here, and another SIM the same name. So a list that a
     * SIM had switched off must not come back through "all lines": unless this phone's own SIM
     * has it off, it is off for all lines. It then stays so when the file is restored again,
     * because the SIM's entry may be one an earlier restore brought. What a SIM here has off stays off when the file does
     * not name that SIM.
     */
    private fun restoredActions(o: JSONObject, mine: Map<String, CallAction>): Map<String, CallAction> {
        val inFile = readActions(o)
        val kept = mine.filter { (line, action) ->
            RingAccountKeys.isSim(line) && action == CallAction.OFF && line !in inFile
        }
        val offOnSim = o.optBoolean("offOnSim") || inFile.isOffOnSim()
        val offForAll = offOnSim && (!mine.isOffOnSim() || mine[ScreeningActions.ALL_LINES] == CallAction.OFF)
        return inFile + kept + if (offForAll) mapOf(ScreeningActions.ALL_LINES to CallAction.OFF) else emptyMap()
    }

    private fun Map<String, CallAction>.isOffOnSim() = any { (line, action) -> RingAccountKeys.isSim(line) && action == CallAction.OFF }

    /** Called only after the user accepted the publisher's terms. Null when [refusal] applies. */
    fun add(offer: SpamListOffer): SubscribedSpamList? {
    val need = run { storeLock.lock(); try { needsLoad() } finally { storeLock.unlock() } }
    if (need) load()
            storeLock.lock()
            try {
        // Saving before the saved lists were read would overwrite them.
        if (refusal(_lists.value, offer) != null) return null
        return SubscribedSpamList(UUID.randomUUID().toString(), offer, termsAcceptedMs = nowMs(), scopeCountries = offer.scopeCountries, hasCopy = false)
            .also { save(_lists.value + it) }
            } finally {
                storeLock.unlock()
            }
    }

    /**
     * One-step validated install (#958): fetch once, validate strictly, then
     * either install the exact snapshot (clean), hold it as pending choice
     * (invalid rows present — nothing persisted, no acceptance stamped), or
     * refuse. Duplicates alone never reach the choice state. The download runs
     * outside the lock, so a slow server never holds up the other lists.
     */
    fun beginAdd(offer: SpamListOffer): AddOutcome {
        // One download at a time, so one choice can never replace another unseen.
        if (!_adding.compareAndSet(false, true)) return AddOutcome.Busy
        _addError.value = null
        _addRefusal.value = null
        _pendingAdd.value = null
        // Saving before the saved lists were read would overwrite them.
        if (needsLoad()) load()
        return try {
            refusal(_lists.value, offer)?.let { return refuseByRule(it) }
            fetchAndAdd(offer)
        } finally {
            _adding.value = false
        }
    }

    private fun fetchAndAdd(offer: SpamListOffer): AddOutcome {
        val temp = SubscribedSpamList(UUID.randomUUID().toString(), offer, termsAcceptedMs = 0)
        val response = try {
            fetchInTime(temp)
        } catch (e: TooLargeException) {
            return refuseAdd(SpamListError.TOO_LARGE)
        } catch (e: IOException) {
            return refuseAdd(SpamListError.NETWORK)
        } catch (e: IllegalArgumentException) {
            return refuseAdd(SpamListError.NETWORK)
        }
        val body = response.body
        if (response.code != HttpURLConnection.HTTP_OK || body == null) {
            return refuseAdd(SpamListError.SERVER)
        }
        return when (val result = SpamListParser.parseValidated(
            body.toString(Charsets.UTF_8), offer.scopeCountries, offer.countryCode)) {
            is SpamListValidation.Failed -> refuseAdd(errorFor(result.problem))
            is SpamListValidation.Accepted ->
                if (result.rejectedCount == 0) {
                    install(offer, result.valid, response.etag, response.lastModified)
                } else {
                    val pending = PendingAdd(
                        offer, result.valid, result.validCount, result.rejectedCount, result.duplicateCount,
                        response.etag, response.lastModified,
                    )
                    _pendingAdd.value = pending
                    AddOutcome.NeedsChoice(pending)
                }
        }
    }

    /** [fetch] with a limit for the whole download: a server that sends a byte now and then never times out. */
    private fun fetchInTime(list: SubscribedSpamList): SpamListResponse {
        val result = LookupBudget(downloadLimitMs).within<Result<SpamListResponse>?>(null) { runCatching { fetch(list) } }
        return (result ?: throw IOException("download took too long")).getOrThrow()
    }

    private fun refuseAdd(error: SpamListError): AddOutcome {
        _addError.value = error
        return AddOutcome.Refused(error)
    }

    private fun refuseByRule(refusal: SpamListRefusal): AddOutcome {
        _addRefusal.value = refusal
        return AddOutcome.RefusedByRule(refusal)
    }

    /**
     * Installs the held validated snapshot exactly as fetched — no second
     * fetch. [expected] must be the very instance the dialog displayed: if a
     * newer download replaced the pending snapshot, the stale confirm is a
     * no-op instead of installing numbers the user never saw (#958 review).
     */
    fun confirmAddValid(expected: PendingAdd): SubscribedSpamList? {
            storeLock.lock()
            try {
        val pending = _pendingAdd.value ?: return null
        if (pending !== expected) return null
        _pendingAdd.value = null
        val outcome = install(
            pending.offer, pending.snapshot, pending.etag, pending.lastModified,
            skipped = pending.rejectedCount,
        )
        return (outcome as? AddOutcome.Installed)?.list
            } finally {
                storeLock.unlock()
            }
    }

    /** Discards a held snapshot: no subscription, no acceptance, no partial copy. */
    fun dismissPendingAdd() {
        // Not synchronized: called on the main thread, and a refresh holds the lock while it parses.
        _pendingAdd.value = null
    }

    /** Checks the rules again: another list may have been added during the download. */
    private fun install(
        offer: SpamListOffer,
        parsed: SpamList,
        etag: String?,
        lastModified: String?,
        skipped: Int = 0,
    ): AddOutcome {
            storeLock.lock()
            try {
        refusal(_lists.value, offer)?.let { return refuseByRule(it) }
        return try {
            AddOutcome.Installed(installSnapshot(offer, parsed, etag, lastModified, skipped))
        } catch (e: IOException) {
            refuseAdd(SpamListError.SAVE_FAILED)
        }
            } finally {
                storeLock.unlock()
            }
    }

    private fun installSnapshot(
        offer: SpamListOffer,
        parsed: SpamList,
        etag: String?,
        lastModified: String?,
        skipped: Int,
    ): SubscribedSpamList {
        val list = SubscribedSpamList(
            id = UUID.randomUUID().toString(),
            offer = offer,
            termsAcceptedMs = nowMs(),
            count = parsed.size,
            coveredCount = parsed.coveredCount,
            updatedMs = nowMs(),
            etag = etag,
            lastModified = lastModified,
            scopeCountries = offer.scopeCountries,
            skipped = skipped,
            copyScope = offer.scopeCountries,
        )
        // Copy first, then index: an IO failure leaves no phantom subscription.
        replace(copyOf(list.id), parsed.toText())
        numbers = numbers + (list.id to parsed)
        try {
            save(_lists.value + list)
        } catch (e: IOException) {
            numbers = numbers - list.id
            copyOf(list.id).delete()
            throw e
        }
        return list
    }

    fun remove(id: String) {
            storeLock.lock()
            try {
        val removedUrl = _lists.value.firstOrNull { it.id == id }?.offer?.url
        // Not removed unless the index could be written; [saveFailed] says so.
        runCatching { save(_lists.value.filterNot { it.id == id }) }.getOrElse { return }
        numbers = numbers - id
        copyOf(id).delete()
        // A prompt still open for the removed list is dead: dismiss it cleanly
        // so no dialog outlives the item it belongs to.
        if (_pendingReview.value?.listId == id) _pendingReview.value = null
        if (removedUrl != null && _pendingAdd.value?.offer?.url == removedUrl) _pendingAdd.value = null
        recomputeHealth()
            } finally {
                storeLock.unlock()
            }
    }

    fun setBlock(id: String, block: Boolean) {
        setAction(CallRule.spamList(id), ScreeningActions.ALL_LINES, if (block) CallAction.REJECT else CallAction.WARN)
    }

    /** [action] null means "same as all lines", or the default when [line] is all lines. */
    fun setAction(rule: CallRule, line: String, action: CallAction?) {
        val id = _lists.value.firstOrNull { it.rule == rule }?.id ?: return
        update(id) { it.copy(actions = if (action == null) it.actions - line else it.actions + (line to action)) }
    }

    /** [others] with the choices for every list. They are kept here, so a removed list leaves none behind. */
    fun withListActions(others: ScreeningActions): ScreeningActions =
        _lists.value.fold(others) { all, list -> all.withRule(list.rule, list.actions) }

    /**
     * [userAsked] is for a refresh the user started from Settings: the size
     * guards still apply, exactly as for an unattended refresh, so an
     * implausible shrink or growth keeps the earlier copy and says why. What
     * [userAsked] adds is the reviewed acceptance: the held download is shown
     * to the user, and only their explicit acceptance of THIS download installs
     * it. Unattended refreshes never install past the guards.
     */
    fun refresh(id: String, userAsked: Boolean = false) {
        val list = _lists.value.firstOrNull { it.id == id } ?: return
        // No download without the user's acceptance of the publisher's terms.
        if (list.termsAcceptedMs <= 0) return
        // ES958 repair: a list restored from a backup that predates
        // declared scopes, whose source is no longer in the catalog, has
        // no reconstructable geographic scope. It stays un-downloaded
        // until the user removes and re-adds it (the re-review), instead
        // of silently downloading worldwide.
        if (list.error == SpamListError.NEEDS_REVIEW) return
        val turn = refreshes.merge(id, 1, Int::plus)!!
        fun superseded() = refreshes[id] != turn
        val response = try {
            // Without a readable copy a 304 answer would leave the list empty for good.
            fetchInTime(if (id in numbers) list else list.copy(etag = null, lastModified = null))
        } catch (e: TooLargeException) {
            return fetchFailed(id, superseded(), SpamListError.TOO_LARGE)
        } catch (e: IOException) {
            return fetchFailed(id, superseded(), SpamListError.NETWORK)
        } catch (e: IllegalArgumentException) {
            // An address Java cannot connect to, such as a port above 65535.
            return fetchFailed(id, superseded(), SpamListError.NETWORK)
        }
        storeLock.lock()
        try {
            if (superseded()) return
            // ES958 repair review: a restore during the fetch may have
            // changed this list's scope. The body was fetched/validated
            // under the captured scope, so installing it now would commit
            // out-of-scope numbers under the new scope. Abort; the next
            // refresh re-fetches under the current scope.
            val current = _lists.value.firstOrNull { it.id == id }
            if (current == null || current.scopeCountries != list.scopeCountries) return
            apply(list, response, userAsked, turn)
        } finally {
            storeLock.unlock()
        }
    }

    /**
     * A download that never arrived changes nothing: the refresh turn it took
     * stays issued (turn IDs are never reused), a held review keeps binding its
     * own refresh by identity, and the reviewed dialog stays actionable instead
     * of rejecting every tap. The row still says why the refresh failed.
     */
    private fun fetchFailed(id: String, superseded: Boolean, error: SpamListError) {
        if (!superseded) fail(id, error, keepReview = true)
    }

    private fun apply(list: SubscribedSpamList, response: SpamListResponse, userAsked: Boolean, turn: Int) {
        val id = list.id
        // Same-body continuity (#958 repair): a refresh that fetched exactly the
        // download already held for review changes nothing. The review stays held
        // with its diff preserved and keeps authorizing this very download by
        // identity. A different body proceeds: every path below invalidates the
        // stale review, and a prior approval bound to the reviewed hash never
        // authorizes a different download.
        val held = _pendingReview.value
        if (held?.listId == id && response.code == HttpURLConnection.HTTP_OK && response.body != null &&
            held.contentHash == sha256(response.body)
        ) {
            return
        }
        // RFC 9110 section 15.4.5: 304 means our stored copy is still current.
        if (response.code == HttpURLConnection.HTTP_NOT_MODIFIED && id in numbers) {
            update(id) { it.copy(updatedMs = nowMs(), error = null) }
            dropStaleReview(id)
            return
        }
        val body = response.body
        if (response.code != HttpURLConnection.HTTP_OK || body == null) return fail(id, SpamListError.SERVER, keepReview = true)
        when (val result = SpamListParser.parseValidated(body.toString(Charsets.UTF_8), list.scopeCountries, list.offer.countryCode)) {
            is SpamListValidation.Failed -> return fail(id, errorFor(result.problem), body)
            is SpamListValidation.Accepted -> {
                val shrunk = result.valid.size * 2 < list.count
                val exploded = grew(list, result.valid)
                when {
                    shrunk -> return keepLastGood(id, list, result, response, userAsked, turn, SpamListError.SHRANK)
                    exploded -> return keepLastGood(id, list, result, response, userAsked, turn, SpamListError.GREW)
                    else -> {
                        // A refresh installs the readable rows at once; the invalid
                        // ones are only counted for the settings note.
                        dropStaleReview(id, response.body)
                        store(id, result.valid, response.etag, response.lastModified, result.rejectedCount)
                    }
                }
            }
        }
    }

    /**
     * A download for [id] overtook a held review: its warning is stale and cannot
     * authorize anything. A download whose bytes are exactly the reviewed ones
     * is the same download already held for review: continuity keeps it held
     * and actionable instead of discarding the user's review.
     */
    private fun dropStaleReview(id: String, body: ByteArray? = null) {
        val held = _pendingReview.value ?: return
        if (held.listId != id) return
        if (body != null && held.contentHash == sha256(body)) return
        _pendingReview.value = null
    }

    /**
     * The size guard kept the new download back: the earlier copy stays in use
     * and the row says why, whether the user asked for the refresh or not —
     * the same protection for a manual and an unattended refresh. A refresh
     * the user started additionally holds the download for review: the reviewed
     * warning shows THIS download, and only the user's explicit acceptance of
     * this very download installs it. An unattended trip never leaves a
     * reviewed warning from an older download alive.
     */
    private fun keepLastGood(
        id: String,
        list: SubscribedSpamList,
        result: SpamListValidation.Accepted,
        response: SpamListResponse,
        userAsked: Boolean,
        turn: Int,
        error: SpamListError,
    ) {
        fail(id, error, response.body)
        if (!userAsked) {
            return
        }
        val body = response.body ?: return
        _pendingReview.value = PendingReview(
            listId = id,
            name = list.offer.name,
            snapshot = result.valid,
            contentHash = sha256(body),
            turn = turn,
            beforeCount = list.count,
            beforeCovered = list.coveredCount,
            rejectedCount = result.rejectedCount,
            etag = response.etag,
            lastModified = response.lastModified,
            tripped = error,
        )
    }

    /**
     * The user accepted the reviewed change: install exactly the reviewed
     * download, nothing else. The acceptance binds THIS download — the very
     * instance the warning showed, with its content hash — so a stale warning
     * from another download, replaced or superseded, cannot authorize an
     * install. A failed save installs nothing: false comes back, the review
     * stays held for a retry and the failure is surfaced, never a silent
     * success.
     */
    fun confirmReview(expected: PendingReview): Boolean {
            storeLock.lock()
            try {
        val held = _pendingReview.value ?: return false
        if (held !== expected || held.contentHash != expected.contentHash) return false
        if (_lists.value.none { it.id == held.listId }) {
            _pendingReview.value = null
            return false
        }
        if (!store(held.listId, held.snapshot, held.etag, held.lastModified, held.rejectedCount)) {
            // Nothing was installed: the save failed. The review stays held so
            // the user can retry the acceptance (re-prompt retry) and the
            // failure is surfaced - never a silent success.
            return false
        }
        _pendingReview.value = null
        return true
            } finally {
                storeLock.unlock()
            }
    }

    /** The user declined the reviewed change: nothing is installed, the earlier copy stays. */
    fun dismissReview() {
        _pendingReview.value = null
    }

    /**
     * True when [fresh] matches over twice as many numbers AND over [GREW_MIN_MORE] more.
     * The old span is stored, so a lost copy does not hide the jump; nothing was
     * installed yet when it is 0. A lost copy of a list saved before spans were recorded has
     * only its row count, so rows are compared with rows.
     */
    private fun grew(old: SubscribedSpamList, fresh: SpamList): Boolean {
        val spanKnown = old.coveredCount > 0
        val before = if (spanKnown) old.coveredCount else old.count.toLong()
        val after = if (spanKnown) fresh.coveredCount else fresh.size.toLong()
        return before > 0 && after > before * 2 && after - before > GREW_MIN_MORE
    }

    fun refreshAll() = _lists.value.forEach { refresh(it.id) }

    /** Every list naming this number; reads the live collections directly (one coherent source). */
    fun find(number: String?, homeCountryCode: String?): List<SubscribedSpamList> {
        val digits = SpamListParser.internationalDigits(number ?: return emptyList(), homeCountryCode) ?: return emptyList()
        val loaded = numbers
        return _lists.value.filter { loaded[it.id]?.contains(digits) == true }
    }

    /**
     * ES-PEI23 obs3 privacy lookup decision: READY checked together with the
     * live collections under one lock - no stale second source, no half-applied
     * publish. null = lookup closed (zero GET).
     */
    fun lookupHits(number: String?, homeCountryCode: String?): List<SubscribedSpamList>? {
        val digits = number?.let { SpamListParser.internationalDigits(it, homeCountryCode) } ?: return null
        if (!storeLock.tryLock()) return null // lock held (loading/mutation): fail closed zero GET this fetch
        try {
            if (healthState != Health.READY) return null
            val loaded = numbers
            return _lists.value.filter { loaded[it.id]?.contains(digits) == true }
        } finally {
            storeLock.unlock()
        }
    }

    /** Scope of a list saved before scopes were recorded: what the catalog declares for that address. */
    private fun catalogScope(url: String): Set<String> =
        SpamListCatalog.offers.firstOrNull { it.url == url }?.scopeCountries.orEmpty()

    /**
     * The scope a backup entry declares, or null when it declares none
     * usable: absent, not a string, blank-but-not-empty, or containing
     * a token that is not one ISO alpha-2 code. An empty string is a
     * valid declaration of a worldwide custom list.
     */
    private fun parseDeclaredScope(o: JSONObject): Set<String>? {
        if (!o.has("scopeCountries")) return null
        val raw = o.opt("scopeCountries") as? String ?: return null
        if (raw.isEmpty()) return emptySet()
        if (raw.isBlank()) return null
        val tokens = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.any { !SCOPE_TOKEN.matches(it) }) return null
        return tokens.toSet()
    }

    private fun errorFor(failed: SpamListParse.Failed) = errorFor(failed.problem)

    private fun errorFor(problem: SpamListProblem) =
        when (problem) {
            SpamListProblem.INCOMPLETE -> SpamListError.INCOMPLETE
            SpamListProblem.TOO_MANY -> SpamListError.TOO_LARGE
            SpamListProblem.UNSUPPORTED_COUNTRY -> SpamListError.UNSUPPORTED_COUNTRY
            else -> SpamListError.NOT_A_LIST
        }

    private fun store(id: String, parsed: SpamList, etag: String?, lastModified: String?, skipped: Int): Boolean {
            storeLock.lock()
            try {
        // Removed while the download ran.
        if (_lists.value.none { it.id == id }) return false
        val old = numbers[id]
        try {
            replace(copyOf(id), parsed.toText())
        } catch (e: IOException) {
            fail(id, SpamListError.SAVE_FAILED, keepReview = true)
            return false
        }
        numbers = numbers + (id to parsed)
        val saved = update(id) {
            it.copy(
                count = parsed.size, coveredCount = parsed.coveredCount, hasCopy = true, updatedMs = nowMs(), error = null,
                etag = etag, lastModified = lastModified,
                skipped = skipped,
                copyScope = it.scopeCountries,
                copyInvalidated = false,
            )
        }
        if (saved) { recomputeHealth(); return true }
        // The index still describes the old copy, so put that back.
        if (old == null) {
            numbers = numbers - id
            copyOf(id).delete()
        } else {
            numbers = numbers + (id to old)
            runCatching { replace(copyOf(id), old.toText()) }
        }
        return false
            } finally {
                storeLock.unlock()
            }
    }

    private fun fail(id: String, error: SpamListError, body: ByteArray? = null, keepReview: Boolean = false) {
        update(id) { it.copy(error = error) }
        if (!keepReview) dropStaleReview(id, body)
    }

    private fun update(id: String, change: (SubscribedSpamList) -> SubscribedSpamList): Boolean {
        storeLock.lock()
        try {
            return runCatching { save(_lists.value.map { if (it.id == id) change(it) else it }) }.isSuccess
        } finally {
            storeLock.unlock()
        }
    }

    /** Writes the index first: when that fails the lists in memory stay as they were. */
    @Throws(IOException::class)
    private fun save(lists: List<SubscribedSpamList>) {
        try {
            replace(index(), JSONArray(lists.map(::toJson)).toString())
        } catch (e: IOException) {
            _saveFailed.value = true
            throw e
        }
        _lists.value = lists
        _saveFailed.value = false
    }

    /**
     * Written beside the target and renamed, so a crash leaves the old file whole.
     * One stream for the temp: write, flush, sync on it, close, then rename — the
     * temp is never reopened, so a vanished temp can never be recreated empty and
     * published over the last good copy. Internal so the durability tests drive
     * it directly; behaviour otherwise unchanged.
     */
    internal fun replace(target: File, text: String) {
        dir.mkdirs()
        val fresh = File(dir, "${target.name}.new")
        val bytes = text.toByteArray(Charsets.UTF_8)
        FileOutputStream(fresh).use { out ->
            out.write(bytes)
            out.flush()
            syncData(out) // data on disk before the rename; its failure fails the write
        }
        if (!fresh.exists() || fresh.length() != bytes.size.toLong()) throw IOException("temp ${fresh.name} lost before rename")
        if (!fresh.renameTo(target)) throw IOException("cannot replace ${target.name}")
        syncDir() // best effort: the renamed entry itself durable; never fails the write
    }

    /**
     * fsync the directory holding [dir] so the rename survives a crash. Best effort
     * and Android-runtime only (android.system.Os): a failure or an unavailable Os
     * (the JVM tests) is tolerated and never fails the write; the rename itself stays
     * atomic, so the worst case without it is the pre-rename state.
     */
    private fun syncDir() {
        runCatching {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }
    }

    /** Best-effort copy of a corrupt index beside it, before any save can replace it. */
    private fun preserveCorruptIndex() {
        runCatching { index().copyTo(File(dir, "lists.json.corrupt"), overwrite = true) }
    }

    /**
     * Removes a downloaded copy for good. If deleting fails, the file is
     * truncated instead, so a reload parses it as unreadable and cannot
     * resurrect numbers the scope no longer allows. (If both fail — the
     * copy path is a directory, say — the reload read fails the same way.)
     */
    private fun invalidateCopy(id: String) {
        val file = copyOf(id)
        if (!file.delete()) runCatching { file.outputStream().use { } }
    }

    private fun index() = File(dir, "lists.json")
    private fun copyOf(id: String) = File(dir, "$id.txt")

    private fun toJson(l: SubscribedSpamList) = JSONObject()
        .put("id", l.id).put("name", l.offer.name).put("url", l.offer.url)
        .put("termsUrl", l.offer.termsUrl).put("termsAcceptedMs", l.termsAcceptedMs)
        .putOpt("license", l.offer.license).putOpt("countryCode", l.offer.countryCode)
        .put("block", l.block).put("actions", actionsJson(l.actions)).put("count", l.count).put("updatedMs", l.updatedMs)
        .putOpt("etag", l.etag).putOpt("lastModified", l.lastModified).putOpt("error", l.error?.name)
        .put("scopeCountries", l.scopeCountries.joinToString(","))
        .putOpt("copyScope", l.copyScope?.joinToString(","))
        .apply { if (l.copyInvalidated) put("copyInvalidated", true) }
        .put("skipped", l.skipped).put("coveredCount", l.coveredCount)

    private fun actionsJson(actions: Map<String, CallAction>) =
        JSONObject().apply { actions.forEach { (line, action) -> put(line, action.key) } }

    /** Before there were actions per line, "block" was the whole choice. An unknown action is dropped. */
    private fun readActions(o: JSONObject): Map<String, CallAction> {
        val saved = o.optJSONObject("actions")
            ?: return if (o.optBoolean("block")) mapOf(ScreeningActions.ALL_LINES to CallAction.REJECT) else emptyMap()
        return saved.keys().asSequence()
            .mapNotNull { line -> CallAction.of(saved.optString(line))?.let { line to it } }.toMap()
    }

    private fun isSimHandle(line: String) = line.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX)

    private fun fromJson(o: JSONObject): SubscribedSpamList {
        fun text(key: String) = if (o.has(key)) o.getString(key) else null
        // Older indexes also carried pendingValid/pendingRejected/... for a held
        // refresh. They are no longer read, and unknown keys are ignored, so
        // such an index still loads (its current copy stays in use).
        return SubscribedSpamList(
            id = o.getString("id"),
            offer = SpamListOffer(
                o.getString("name"), o.getString("url"), o.getString("termsUrl"),
                license = text("license"), countryCode = text("countryCode"),
            ),
            termsAcceptedMs = o.getLong("termsAcceptedMs"),
            actions = readActions(o), count = o.getInt("count"), updatedMs = o.getLong("updatedMs"),
            etag = text("etag"), lastModified = text("lastModified"),
            error = SpamListError.entries.firstOrNull { it.name == text("error") },
            scopeCountries = text("scopeCountries")?.split(',')?.filter { it.isNotEmpty() }?.toSet()
                ?: catalogScope(o.getString("url")),
            copyScope = if (o.has("copyScope")) {
                o.optString("copyScope").split(',').filter { it.isNotEmpty() }.toSet()
            } else {
                null
            },
            copyInvalidated = o.optBoolean("copyInvalidated", false),
            skipped = if (o.has("skipped")) o.getInt("skipped") else 0,
            // An older index has only the row count; the span stays unknown until a copy is read.
            coveredCount = o.optLong("coveredCount"),
        )
    }

    companion object {
        const val MAX_LISTS = 10
        const val MAX_BYTES = 5 * 1024 * 1024
        private const val TIMEOUT_MS = 30_000
        private const val DOWNLOAD_LIMIT_MS = 120_000L
        /** A refresh must gain more than this many numbers (and double) to look implausible. */
        private const val GREW_MIN_MORE = 1_000L

        /** The download bytes the reviewed warning showed; the acceptance binds this hash. */
        private fun sha256(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** Not one of the suggested addresses, so the user typed it. */
        fun isPrivate(url: String) = SpamListCatalog.offers.none { it.url == url }

        fun refusal(lists: List<SubscribedSpamList>, offer: SpamListOffer): SpamListRefusal? = when {
            lists.any { it.offer.url == offer.url } -> SpamListRefusal.DUPLICATE
            lists.size >= MAX_LISTS -> SpamListRefusal.FULL
            else -> null
        }

        /** Java follows redirects only within https, so a list cannot be moved to plain http. */
        private fun download(list: SubscribedSpamList): SpamListResponse {
            val connection = URL(list.offer.url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.setRequestProperty("User-Agent", "EvenSteven")
                // RFC 9110 section 13.1: ask only for a version newer than ours.
                if (list.count > 0) {
                    list.etag?.let { connection.setRequestProperty("If-None-Match", it) }
                    list.lastModified?.let { connection.setRequestProperty("If-Modified-Since", it) }
                }
                val code = connection.responseCode
                val body = if (code == HttpURLConnection.HTTP_OK) connection.inputStream.use(::readCapped) else null
                return SpamListResponse(
                    code, body, connection.getHeaderField("ETag"), connection.getHeaderField("Last-Modified"),
                )
            } finally {
                connection.disconnect()
            }
        }

        internal fun readCapped(input: java.io.InputStream): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) return out.toByteArray()
                // Set when the download limit is over.
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                out.write(buffer, 0, n)
                if (out.size() > MAX_BYTES) throw TooLargeException()
            }
        }
    }
}
