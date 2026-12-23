package org.evensteven.phone.spamlist

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.screening.SpamList
import org.evensteven.phone.screening.SpamListParse
import org.evensteven.phone.screening.SpamListParser
import org.evensteven.phone.screening.SpamListProblem
import org.evensteven.phone.screening.SpamListValidation
import org.json.JSONArray
import org.json.JSONObject

/** Why the last refresh kept the older copy. The name is stored. */
internal enum class SpamListError { NETWORK, SERVER, TOO_LARGE, NOT_A_LIST, INCOMPLETE, SHRANK }

internal data class SubscribedSpamList(
    val id: String,
    val offer: SpamListOffer,
    val termsAcceptedMs: Long,
    val block: Boolean = false,
    val count: Int = 0,
    val updatedMs: Long = 0,
    val etag: String? = null,
    val lastModified: String? = null,
    val error: SpamListError? = null,
    /** Declared coverage scope (ISO), persisted; empty = verifiable-international only. */
    val scopeCountries: Set<String> = emptySet(),
    /** Pending validated refresh awaiting the user's choice (#958), null when none. */
    val pendingValid: Int? = null,
    val pendingRejected: Int? = null,
    val pendingDuplicates: Int? = null,
    val pendingEtag: String? = null,
    val pendingLastModified: String? = null,
    /** SHA-256 hex of the pending snapshot file, for stale-dialog identity. */
    val pendingHash: String? = null,
)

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

internal fun sha256Hex(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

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

internal data class SpamListHit(val listName: String, val block: Boolean)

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
) {
    private val _lists = MutableStateFlow<List<SubscribedSpamList>>(emptyList())
    val lists: StateFlow<List<SubscribedSpamList>> = _lists.asStateFlow()

    private val _pendingAdd = MutableStateFlow<PendingAdd?>(null)
    val pendingAdd: StateFlow<PendingAdd?> = _pendingAdd.asStateFlow()

    private val _addError = MutableStateFlow<SpamListError?>(null)
    val addError: StateFlow<SpamListError?> = _addError.asStateFlow()

    /** True while [beginAdd] downloads, so the screen can say so. */
    private val _adding = MutableStateFlow(false)
    val adding: StateFlow<Boolean> = _adding.asStateFlow()

    private val _addRefusal = MutableStateFlow<SpamListRefusal?>(null)
    /** A rule that applied only once the download had finished. */
    val addRefusal: StateFlow<SpamListRefusal?> = _addRefusal.asStateFlow()

    /** Latest refresh started per list: an older download that finishes late is dropped. */
    private val refreshes = ConcurrentHashMap<String, Int>()

    @Volatile
    private var numbers: Map<String, SpamList> = emptyMap()

    private val loaded = CountDownLatch(1)

    /** Waits until [load] has finished, at most [timeoutMs]. */
    fun awaitLoaded(timeoutMs: Long): Boolean = loaded.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun load() = try {
        readSaved()
    } finally {
        loaded.countDown()
    }

    @Synchronized
    private fun readSaved() {
        val saved = runCatching { JSONArray(index().readText()) }.getOrNull() ?: return
        val lists = (0 until saved.length()).mapNotNull { runCatching { fromJson(saved.getJSONObject(it)) }.getOrNull() }
        numbers = lists.mapNotNull { list ->
            val text = runCatching { copyOf(list.id).readText() }.getOrNull() ?: return@mapNotNull null
            (SpamListParser.parse(text, null) as? SpamListParse.Ok)?.let { list.id to it.list }
        }.toMap()
        _lists.value = lists
    }

    /** Called only after the user accepted the publisher's terms. Null when [refusal] applies. */
    @Synchronized
    fun add(offer: SpamListOffer): SubscribedSpamList? {
        // Saving before the saved lists were read would overwrite them.
        if (loaded.count > 0) load()
        if (refusal(_lists.value, offer) != null) return null
        return SubscribedSpamList(UUID.randomUUID().toString(), offer, termsAcceptedMs = nowMs(), scopeCountries = offer.scopeCountries)
            .also { save(_lists.value + it) }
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
        if (loaded.count > 0) load()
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
            fetch(temp)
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
    @Synchronized
    fun confirmAddValid(expected: PendingAdd): SubscribedSpamList? {
        val pending = _pendingAdd.value ?: return null
        if (pending !== expected) return null
        _pendingAdd.value = null
        val outcome = install(pending.offer, pending.snapshot, pending.etag, pending.lastModified)
        return (outcome as? AddOutcome.Installed)?.list
    }

    /** Discards a held snapshot: no subscription, no acceptance, no partial copy. */
    @Synchronized
    fun dismissPendingAdd() {
        _pendingAdd.value = null
    }

    /** Checks the rules again: another list may have been added during the download. */
    @Synchronized
    private fun install(offer: SpamListOffer, parsed: SpamList, etag: String?, lastModified: String?): AddOutcome {
        refusal(_lists.value, offer)?.let { return refuseByRule(it) }
        return try {
            AddOutcome.Installed(installSnapshot(offer, parsed, etag, lastModified))
        } catch (e: IOException) {
            refuseAdd(SpamListError.INCOMPLETE)
        }
    }

    private fun installSnapshot(
        offer: SpamListOffer,
        parsed: SpamList,
        etag: String?,
        lastModified: String?,
    ): SubscribedSpamList {
        val list = SubscribedSpamList(
            id = UUID.randomUUID().toString(),
            offer = offer,
            termsAcceptedMs = nowMs(),
            count = parsed.size,
            updatedMs = nowMs(),
            etag = etag,
            lastModified = lastModified,
            scopeCountries = offer.scopeCountries,
        )
        // Copy first, then index: an IO failure leaves no phantom subscription.
        replace(copyOf(list.id), parsed.toText())
        numbers = numbers + (list.id to parsed)
        save(_lists.value + list)
        return list
    }

    @Synchronized
    fun remove(id: String) {
        save(_lists.value.filterNot { it.id == id })
        numbers = numbers - id
        copyOf(id).delete()
        clearPendingFile(id)
    }

    fun setBlock(id: String, block: Boolean) = update(id) { it.copy(block = block) }

    /** [acceptSmaller] is for a refresh the user asked for: the list may really have shrunk. */
    fun refresh(id: String, acceptSmaller: Boolean = false) {
        val list = _lists.value.firstOrNull { it.id == id } ?: return
        val turn = refreshes.merge(id, 1, Int::plus)
        fun superseded() = refreshes[id] != turn
        val response = try {
            fetch(list)
        } catch (e: TooLargeException) {
            return failUnless(superseded(), id, SpamListError.TOO_LARGE)
        } catch (e: IOException) {
            return failUnless(superseded(), id, SpamListError.NETWORK)
        } catch (e: IllegalArgumentException) {
            // An address Java cannot connect to, such as a port above 65535.
            return failUnless(superseded(), id, SpamListError.NETWORK)
        }
        synchronized(this) {
            if (superseded()) return
            apply(list, response, acceptSmaller)
        }
    }

    private fun apply(list: SubscribedSpamList, response: SpamListResponse, acceptSmaller: Boolean) {
        val id = list.id
        // RFC 9110 section 15.4.5: 304 means our stored copy is still current.
        if (response.code == HttpURLConnection.HTTP_NOT_MODIFIED && id in numbers) {
            return update(id) { it.copy(updatedMs = nowMs(), error = null) }
        }
        val body = response.body
        if (response.code != HttpURLConnection.HTTP_OK || body == null) return fail(id, SpamListError.SERVER)
        when (val result = SpamListParser.parseValidated(body.toString(Charsets.UTF_8), list.scopeCountries, list.offer.countryCode)) {
            is SpamListValidation.Failed -> return fail(id, errorFor(result.problem))
            is SpamListValidation.Accepted -> {
                if (result.rejectedCount > 0) {
                    // #958: keep the last good copy untouched; hold the validated
                    // snapshot as explicit-choice pending state (no background
                    // dialog, no silent activation of a changed list).
                    holdPending(id, result, response)
                    return
                }
                if (!acceptSmaller && result.valid.size * 2 < list.count) return fail(id, SpamListError.SHRANK)
                store(id, result.valid, response)
            }
        }
    }

    fun refreshAll() = _lists.value.forEach { refresh(it.id) }

    /** The first list naming this number; a list that blocks goes before one that warns. */
    fun find(number: String?, homeCountryCode: String?): SpamListHit? {
        val digits = SpamListParser.internationalDigits(number ?: return null, homeCountryCode) ?: return null
        val loaded = numbers
        return _lists.value.sortedByDescending { it.block }
            .firstOrNull { loaded[it.id]?.contains(digits) == true }
            ?.let { SpamListHit(it.offer.name, it.block) }
    }

    /** Scope of a list saved before scopes were recorded: what the catalog declares for that address. */
    private fun catalogScope(url: String): Set<String> =
        SpamListCatalog.offers.firstOrNull { it.url == url }?.scopeCountries.orEmpty()

    @Synchronized
    private fun holdPending(id: String, result: SpamListValidation.Accepted, response: SpamListResponse) {
        // Removed while the download ran.
        if (_lists.value.none { it.id == id }) return
        try {
            replace(pendingOf(id), result.valid.toText())
        } catch (e: IOException) {
            return fail(id, SpamListError.INCOMPLETE)
        }
        update(id) {
            it.copy(
                error = null,
                pendingValid = result.validCount,
                pendingRejected = result.rejectedCount,
                pendingDuplicates = result.duplicateCount,
                pendingEtag = response.etag,
                pendingLastModified = response.lastModified,
                pendingHash = sha256Hex(result.valid.toText()),
            )
        }
    }

    /** Installs the held validated refresh snapshot exactly; no second fetch. */
    @Synchronized
    fun confirmRefreshValid(id: String, expectedHash: String? = null, forceAcceptSmaller: Boolean = false): Boolean {
        val list = _lists.value.firstOrNull { it.id == id } ?: return false
        if (list.pendingValid == null) return false
        val text = runCatching { pendingOf(id).readText() }.getOrNull() ?: return false
        // Identity + shrink protection (#958 review): the dialog must confirm
        // the exact snapshot it displayed; a material shrink needs the
        // dialog's explicit force (counts were shown), never background paths.
        if (expectedHash != null && sha256Hex(text) != expectedHash) return false
        if (!forceAcceptSmaller && list.pendingValid * 2 < list.count) return false
        val parsed = (SpamListParser.parse(text, null) as? SpamListParse.Ok)?.list ?: return false
        if (parsed.size != list.pendingValid) return false
        try {
            replace(copyOf(id), parsed.toText())
        } catch (e: IOException) {
            return false
        }
        numbers = numbers + (id to parsed)
        clearPendingFile(id)
        update(id) {
            it.copy(
                count = parsed.size, updatedMs = nowMs(), error = null,
                etag = list.pendingEtag, lastModified = list.pendingLastModified,
                pendingValid = null, pendingRejected = null, pendingDuplicates = null,
                pendingEtag = null, pendingLastModified = null, pendingHash = null,
            )
        }
        return true
    }

    /** Discards a held refresh snapshot; the current copy stays untouched. */
    @Synchronized
    fun dismissRefreshPending(id: String) {
        clearPendingFile(id)
        update(id) {
            it.copy(
                pendingValid = null, pendingRejected = null, pendingDuplicates = null,
                pendingEtag = null, pendingLastModified = null, pendingHash = null,
            )
        }
    }

    private fun clearPendingFile(id: String) {
        runCatching { pendingOf(id).delete() }
    }

    private fun errorFor(failed: SpamListParse.Failed) = errorFor(failed.problem)

    private fun errorFor(problem: SpamListProblem) =
        when (problem) {
            SpamListProblem.INCOMPLETE -> SpamListError.INCOMPLETE
            SpamListProblem.TOO_MANY -> SpamListError.TOO_LARGE
            else -> SpamListError.NOT_A_LIST
        }

    @Synchronized
    private fun store(id: String, parsed: SpamList, response: SpamListResponse) {
        // Removed while the download ran.
        if (_lists.value.none { it.id == id }) return
        try {
            replace(copyOf(id), parsed.toText())
        } catch (e: IOException) {
            return fail(id, SpamListError.INCOMPLETE)
        }
        numbers = numbers + (id to parsed)
        // Only now: a failed write keeps the held snapshot usable.
        clearPendingFile(id)
        update(id) {
            it.copy(
                count = parsed.size, updatedMs = nowMs(), error = null,
                etag = response.etag, lastModified = response.lastModified,
                pendingValid = null, pendingRejected = null, pendingDuplicates = null,
                pendingEtag = null, pendingLastModified = null, pendingHash = null,
            )
        }
    }

    @Synchronized
    private fun failUnless(superseded: Boolean, id: String, error: SpamListError) {
        if (!superseded) fail(id, error)
    }

    private fun fail(id: String, error: SpamListError) = update(id) { it.copy(error = error) }

    @Synchronized
    private fun update(id: String, change: (SubscribedSpamList) -> SubscribedSpamList) =
        save(_lists.value.map { if (it.id == id) change(it) else it })

    private fun save(lists: List<SubscribedSpamList>) {
        _lists.value = lists
        runCatching { replace(index(), JSONArray(lists.map(::toJson)).toString()) }
    }

    /** Written beside the target and renamed, so a crash leaves the old file whole. */
    private fun replace(target: File, text: String) {
        dir.mkdirs()
        val fresh = File(dir, "${target.name}.new")
        fresh.writeText(text)
        if (!fresh.renameTo(target)) throw IOException("cannot replace ${target.name}")
    }

    private fun index() = File(dir, "lists.json")
    private fun copyOf(id: String) = File(dir, "$id.txt")
    private fun pendingOf(id: String) = File(dir, "$id.pending.txt")

    private fun toJson(l: SubscribedSpamList) = JSONObject()
        .put("id", l.id).put("name", l.offer.name).put("url", l.offer.url)
        .put("termsUrl", l.offer.termsUrl).put("termsAcceptedMs", l.termsAcceptedMs)
        .putOpt("license", l.offer.license).putOpt("countryCode", l.offer.countryCode)
        .put("block", l.block).put("count", l.count).put("updatedMs", l.updatedMs)
        .putOpt("etag", l.etag).putOpt("lastModified", l.lastModified).putOpt("error", l.error?.name)
        .put("scopeCountries", l.scopeCountries.joinToString(","))
        .putOpt("pendingValid", l.pendingValid).putOpt("pendingRejected", l.pendingRejected)
        .putOpt("pendingDuplicates", l.pendingDuplicates)
        .putOpt("pendingEtag", l.pendingEtag).putOpt("pendingLastModified", l.pendingLastModified)
        .putOpt("pendingHash", l.pendingHash)

    private fun fromJson(o: JSONObject): SubscribedSpamList {
        fun text(key: String) = if (o.has(key)) o.getString(key) else null
        return SubscribedSpamList(
            id = o.getString("id"),
            offer = SpamListOffer(
                o.getString("name"), o.getString("url"), o.getString("termsUrl"),
                license = text("license"), countryCode = text("countryCode"),
            ),
            termsAcceptedMs = o.getLong("termsAcceptedMs"),
            block = o.getBoolean("block"), count = o.getInt("count"), updatedMs = o.getLong("updatedMs"),
            etag = text("etag"), lastModified = text("lastModified"),
            error = SpamListError.entries.firstOrNull { it.name == text("error") },
            scopeCountries = text("scopeCountries")?.split(',')?.filter { it.isNotEmpty() }?.toSet()
                ?: catalogScope(o.getString("url")),
            pendingValid = if (o.has("pendingValid")) o.getInt("pendingValid") else null,
            pendingRejected = if (o.has("pendingRejected")) o.getInt("pendingRejected") else null,
            pendingDuplicates = if (o.has("pendingDuplicates")) o.getInt("pendingDuplicates") else null,
            pendingEtag = text("pendingEtag"),
            pendingLastModified = text("pendingLastModified"),
            pendingHash = text("pendingHash"),
        )
    }

    companion object {
        const val MAX_LISTS = 10
        const val MAX_BYTES = 5 * 1024 * 1024
        private const val TIMEOUT_MS = 30_000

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
                out.write(buffer, 0, n)
                if (out.size() > MAX_BYTES) throw TooLargeException()
            }
        }
    }
}
