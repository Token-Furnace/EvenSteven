package org.evensteven.phone.spamlist

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.screening.SpamList
import org.evensteven.phone.screening.SpamListParse
import org.evensteven.phone.screening.SpamListParser
import org.evensteven.phone.screening.SpamListProblem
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
)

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
        return SubscribedSpamList(UUID.randomUUID().toString(), offer, termsAcceptedMs = nowMs())
            .also { save(_lists.value + it) }
    }

    @Synchronized
    fun remove(id: String) {
        save(_lists.value.filterNot { it.id == id })
        numbers = numbers - id
        copyOf(id).delete()
    }

    fun setBlock(id: String, block: Boolean) = update(id) { it.copy(block = block) }

    /** [acceptSmaller] is for a refresh the user asked for: the list may really have shrunk. */
    fun refresh(id: String, acceptSmaller: Boolean = false) {
        val list = _lists.value.firstOrNull { it.id == id } ?: return
        val response = try {
            fetch(list)
        } catch (e: TooLargeException) {
            return fail(id, SpamListError.TOO_LARGE)
        } catch (e: IOException) {
            return fail(id, SpamListError.NETWORK)
        } catch (e: IllegalArgumentException) {
            // An address Java cannot connect to, such as a port above 65535.
            return fail(id, SpamListError.NETWORK)
        }
        // RFC 9110 section 15.4.5: 304 means our stored copy is still current.
        if (response.code == HttpURLConnection.HTTP_NOT_MODIFIED && id in numbers) {
            return update(id) { it.copy(updatedMs = nowMs(), error = null) }
        }
        val body = response.body
        if (response.code != HttpURLConnection.HTTP_OK || body == null) return fail(id, SpamListError.SERVER)
        val parsed = when (val result = SpamListParser.parse(body.toString(Charsets.UTF_8), list.offer.countryCode)) {
            is SpamListParse.Ok -> result.list
            is SpamListParse.Failed -> return fail(id, errorFor(result))
        }
        if (!acceptSmaller && parsed.size * 2 < list.count) return fail(id, SpamListError.SHRANK)
        store(id, parsed, response)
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

    private fun errorFor(failed: SpamListParse.Failed) =
        when (failed.problem) {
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
        update(id) {
            it.copy(
                count = parsed.size, updatedMs = nowMs(), error = null,
                etag = response.etag, lastModified = response.lastModified,
            )
        }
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

    private fun toJson(l: SubscribedSpamList) = JSONObject()
        .put("id", l.id).put("name", l.offer.name).put("url", l.offer.url)
        .put("termsUrl", l.offer.termsUrl).put("termsAcceptedMs", l.termsAcceptedMs)
        .putOpt("license", l.offer.license).putOpt("countryCode", l.offer.countryCode)
        .put("block", l.block).put("count", l.count).put("updatedMs", l.updatedMs)
        .putOpt("etag", l.etag).putOpt("lastModified", l.lastModified).putOpt("error", l.error?.name)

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
