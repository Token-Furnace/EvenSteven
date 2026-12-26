package org.evensteven.phone.messaging

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest

/** What one GET of the mailbox gave. */
sealed class MailboxAnswer {
    class Whole(val bytes: ByteArray) : MailboxAnswer()

    /** The start of an answer: it is longer than allowed ([overLimit]) or the connection broke off. */
    class Partial(val bytes: ByteArray, val overLimit: Boolean) : MailboxAnswer()

    /** Nothing usable; [status] is the HTTP status, null when the server did not answer. */
    class Failed(val status: Int?) : MailboxAnswer()
}

/** The only I/O of [NtfyMailboxPort]: one GET, at most [maxBytes] bytes. */
interface MailboxHttp {
    /** The whole answer; null on any failure, redirect, non-200 or longer answer. */
    fun get(url: String, maxBytes: Int): ByteArray?

    /** The same GET, telling the failures apart and keeping what arrived of a long or broken answer. */
    fun read(url: String, maxBytes: Int): MailboxAnswer =
        get(url, maxBytes)?.let { MailboxAnswer.Whole(it) } ?: MailboxAnswer.Failed(null)
}

/** Default JVM implementation: HTTPS only (plain HTTP only to this device for tests), redirects off, bounded read. */
object UrlConnectionMailboxHttp : MailboxHttp {
    private val LOCAL_TEST_HOSTS = setOf("127.0.0.1", "localhost")

    override fun get(url: String, maxBytes: Int): ByteArray? = (request(url, maxBytes, keepStart = false) as? MailboxAnswer.Whole)?.bytes

    override fun read(url: String, maxBytes: Int): MailboxAnswer = request(url, maxBytes, keepStart = true)

    private fun request(url: String, maxBytes: Int, keepStart: Boolean): MailboxAnswer {
        val refused = MailboxAnswer.Failed(null)
        if (maxBytes <= 0) return refused
        if (url.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return refused
        val uri = runCatching { URI(url) }.getOrNull() ?: return refused
        val safe = uri.scheme?.equals("https", ignoreCase = true) == true ||
            (uri.scheme?.equals("http", ignoreCase = true) == true && uri.host in LOCAL_TEST_HOSTS)
        if (!safe || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return refused
        var connection: HttpURLConnection? = null
        return try {
            connection = uri.toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false // a redirect would carry the topic or a picture link elsewhere
            connection.useCaches = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "EvenSteven/1.2")
            val code = connection.responseCode
            if (code != 200) return MailboxAnswer.Failed(code)
            val announced = connection.contentLengthLong
            if (!keepStart && announced > maxBytes) return refused
            connection.inputStream.use { readAtMost(it, maxBytes, announced) }
        } catch (_: Throwable) {
            refused
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readAtMost(stream: InputStream, limit: Int, announced: Long): MailboxAnswer {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        while (true) {
            val n = try {
                stream.read(buffer)
            } catch (_: IOException) {
                return MailboxAnswer.Partial(out.toByteArray(), overLimit = false)
            }
            if (n < 0) {
                // Some HTTP stacks report a connection closed too early as a normal end.
                return if (out.size() < announced) MailboxAnswer.Partial(out.toByteArray(), overLimit = false)
                else MailboxAnswer.Whole(out.toByteArray())
            }
            val room = limit - out.size()
            out.write(buffer, 0, minOf(n, room))
            if (n > room) return MailboxAnswer.Partial(out.toByteArray(), overLimit = true)
        }
    }
}

/**
 * The voip.ms webhook mailbox: an ntfy topic that belongs to the app, read as
 * a [ProviderMessagePort]. ntfy stores every post to the topic; this port
 * polls it with `since=`, fetches over-long bodies from the same ntfy server
 * only, checks each body with [VoipMsWebhook] and fetches pictures from
 * voip.ms. It never sends. Blocking: off-main-thread only.
 *
 * No text may be lost silently (#925): the cursor passes an entry only when
 * its text is in the page, when it can never be read (the page then carries
 * an [ProviderIncoming.unreadable] entry for it), or when [VoipMsWebhook]
 * rejects it as not a genuine text to this line, which is only counted. A
 * text for another number is also reported with the page: with a wrong number
 * set for the line that is every text.
 */
class NtfyMailboxPort(
    private val topicUrl: String,
    private val lineNumber: String,
    private val http: MailboxHttp = UrlConnectionMailboxHttp,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : ProviderMessagePort {
    private val topic: URI
    private val base: String
    private val skipCounts = mutableMapOf<String, Int>()

    init {
        val trimmed = topicUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
        require(uri != null && isAllowedTopicUri(uri)) { "topicUrl must be an https address of a server and one topic" }
        topic = uri
        base = trimmed.trimEnd('/')
    }

    override fun fetch(cursor: String): ProviderFetch {
        // Without the line's own number every text would be rejected as sent to somebody else.
        if (NanpNumber.digits(lineNumber) == null) return ProviderFetch.Unavailable("mailbox_line_number_missing")
        val since = if (cursor.isEmpty()) "all" else URLEncoder.encode(cursor, "UTF-8")
        val url = "$base/json?poll=1&since=$since"
        val answer = read(url, MAX_PAGE_BYTES)
        val page = when (answer) {
            is MailboxAnswer.Whole -> String(answer.bytes, Charsets.UTF_8)
            // The last line may be cut: only entries with their line end count.
            is MailboxAnswer.Partial -> String(answer.bytes, Charsets.UTF_8).substringBeforeLast('\n', "")
            is MailboxAnswer.Failed -> return ProviderFetch.Unavailable("mailbox_unreachable")
        }

        val incoming = mutableListOf<ProviderIncoming>()
        val seen = HashSet<String>()
        var lastId = cursor
        // Cursor before the first entry whose attachment is still unreachable. The next poll
        // must start again at that entry: duplicates on that re-fetch are handled downstream
        // (store isStored / the in-page seen set), so re-sending these texts is safe.
        var heldCursor: String? = null
        var otherNumber = false
        for (rawLine in page.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val entry = runCatching { JSONObject(line) }.getOrNull()
            if (entry == null) {
                // #1142: a line that is not JSON may be a text in a changed
                // format; show it as unreadable instead of counting a skip
                // nobody ever sees while the cursor moves past it.
                count("line_not_json")
                incoming += unreadable("line-${line.hashCode()}", nowSeconds() * 1000)
                continue
            }
            if (entry.opt("event") != "message") continue
            val id = entry.opt("id") as? String
            val body = when (val read = bodyOf(entry)) {
                is Body.Content -> read.text
                Body.Unreadable -> {
                    incoming += unreadable(entry, id ?: "line-${line.hashCode()}")
                    null
                }
                // Skip only this entry's body: count it, remember the cursor from before it
                // (first held entry wins), and keep collecting later texts in the same page.
                // The cursor stays before this entry so the next poll re-fetches from it. A
                // page, not Unavailable: that would hold back the pictures of the texts already
                // stored and keep a first sync open, whose later texts are stored as read without
                // a notice.
                Body.Later -> {
                    count("attachment_unreachable")
                    if (heldCursor == null) heldCursor = lastId
                    continue
                }
            }
            if (!id.isNullOrEmpty()) lastId = id
            if (body == null) continue
            when (val result = VoipMsWebhook.check(body, lineNumber)) {
                is VoipMsWebhook.Result.Accepted -> {
                    if (seen.add(result.incoming.providerId)) incoming += dated(result.incoming, entry) else count("duplicate")
                }
                is VoipMsWebhook.Result.Rejected -> {
                    count("rejected_" + result.reason.name.lowercase())
                    if (result.reason == VoipMsWebhook.Reason.TO_MISMATCH) otherNumber = true
                    // Gates that mean "looked like a text for this line but
                    // unreadable" (#1142: a format change must not make every
                    // text vanish). Wrong-event posts and texts for another
                    // number stay counted/passed-over only, as before.
                    if (result.reason in UNREADABLE_REJECTIONS) incoming += unreadable(entry, id ?: "line-${line.hashCode()}")
                }
            }
        }
        val more = answer is MailboxAnswer.Partial
        // A held entry is not passed: the cursor stays before it, never past a held entry. When
        // held, more=false so a page is returned (not Unavailable), and the next poll re-fetches
        // from the held entry.
        val pageCursor = heldCursor ?: lastId
        val pageMore = if (heldCursor != null) false else more
        // Not an empty page: the sync would take that for the end of the mailbox.
        if (pageMore && pageCursor == cursor) return ProviderFetch.Unavailable("mailbox_unreachable")
        return ProviderFetch.Page(incoming, emptyList(), pageCursor, pageMore, otherNumber)
    }

    private fun read(url: String, maxBytes: Int): MailboxAnswer = try {
        http.read(url, maxBytes)
    } catch (_: Throwable) {
        MailboxAnswer.Failed(null)
    }

    private fun dated(message: ProviderIncoming, entry: JSONObject) =
        if (message.timestampMs > 0) message else message.copy(timestampMs = entryTimeMs(entry))

    private fun entryTimeMs(entry: JSONObject): Long = (secondsOf(entry, "time") ?: nowSeconds()) * 1000

    /** Stands for a text whose content is gone. The sender was in that content, so it is unknown. */
    private fun unreadable(entry: JSONObject, id: String) = unreadable(id, entryTimeMs(entry))

    private fun unreadable(id: String, timestampMs: Long) = ProviderIncoming(
        providerId = "mailbox-unreadable:$id",
        peer = UNREADABLE_PEER,
        timestampMs = timestampMs,
        text = String(),
        media = emptyList(),
        unreadable = true,
    )

    override fun media(ref: String): ByteArray? {
        if (!VoipMsWebhook.isAllowedMediaUrl(ref)) return null
        return try {
            http.get(ref, MAX_INCOMING_MEDIA_BYTES)
        } catch (_: Throwable) {
            null
        }?.takeIf { it.isNotEmpty() && it.size <= MAX_INCOMING_MEDIA_BYTES }
    }

    override fun send(message: ProviderOutgoing): ProviderSendOutcome =
        ProviderSendOutcome.Answered(ProviderStatus.REFUSED)

    override val retriesNoAnswer: Boolean get() = false

    override val canSend: Boolean get() = false

    override val cursorScope: String get() = CURSOR_SCOPE

    /** The key is a digest: the topic is a secret and the key is stored in plain preferences. */
    override val mailbox = MailboxIdentity(
        key = MessageDigest.getInstance("SHA-256").digest(base.toByteArray()).joinToString("") { "%02x".format(it) },
        number = NanpNumber.digits(lineNumber),
    )

    /** Counts of skipped mailbox items by fixed reason; never message content. */
    fun skipCounts(): Map<String, Int> = synchronized(skipCounts) { skipCounts.toMap() }

    private sealed class Body {
        class Content(val text: String) : Body()
        object Unreadable : Body()
        object Later : Body()
    }

    private fun bodyOf(entry: JSONObject): Body {
        val attachment = entry.opt("attachment")
        if (attachment == null || attachment == JSONObject.NULL) {
            val message = entry.opt("message")
            if (message is String) return Body.Content(message)
            // #1142: a message event with no readable text (e.g. the field
            // was renamed) is shown as unreadable, never skipped silently.
            return unreadable("message_missing")
        }
        val url = (attachment as? JSONObject)?.opt("url") as? String
        val size = ((attachment as? JSONObject)?.opt("size") as? Number)?.toString()?.toLongOrNull()
        if (attachment !is JSONObject || url == null || size == null || size < 0) return unreadable("attachment_invalid")
        if (size > MAX_ATTACHMENT_BYTES) return unreadable("attachment_too_large")
        if (!sameServer(url)) return unreadable("attachment_foreign")
        return when (val answer = read(url, MAX_ATTACHMENT_BYTES)) {
            is MailboxAnswer.Whole ->
                if (answer.bytes.size > MAX_ATTACHMENT_BYTES) unreadable("attachment_too_large")
                else Body.Content(String(answer.bytes, Charsets.UTF_8))
            is MailboxAnswer.Partial ->
                if (answer.overLimit) unreadable("attachment_too_large") else laterOrGone(entry, attachment)
            is MailboxAnswer.Failed ->
                if (answer.status in GONE_STATUSES) unreadable("attachment_gone") else laterOrGone(entry, attachment)
        }
    }

    private fun unreadable(reason: String): Body {
        count(reason)
        return Body.Unreadable
    }

    /**
     * ntfy keeps an attachment (3 hours by default) for a shorter time than
     * the entry (12 hours). Once the attachment must be gone, waiting longer
     * would only hold back later texts until the server drops this entry too,
     * and then nobody would learn about it.
     */
    private fun laterOrGone(entry: JSONObject, attachment: JSONObject): Body {
        val expires = secondsOf(attachment, "expires")
            ?: secondsOf(entry, "time")?.plus(DEFAULT_ATTACHMENT_SECONDS)
            ?: return Body.Later
        return if (nowSeconds() > expires + ATTACHMENT_GRACE_SECONDS) unreadable("attachment_gone") else Body.Later
    }

    private fun secondsOf(from: JSONObject, key: String): Long? = (from.opt(key) as? Number)?.toLong()?.takeIf { it > 0 }

    private fun sameServer(url: String): Boolean {
        if (url.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.isAbsolute || uri.isOpaque) return false
        if (uri.rawUserInfo != null || uri.userInfo != null) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (scheme != topic.scheme?.lowercase() || host != topic.host?.lowercase()) return false
        return effectivePort(uri) == effectivePort(topic)
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme?.equals("https", ignoreCase = true) == true -> 443
        else -> 80
    }

    private fun isAllowedTopicUri(uri: URI): Boolean {
        if (!uri.isAbsolute || uri.isOpaque) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host ?: return false
        if (host.isBlank()) return false
        val safe = scheme == "https" || (scheme == "http" && host in LOCAL_TEST_HOSTS)
        if (!safe) return false
        if (uri.rawUserInfo != null || uri.userInfo != null) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        val path = uri.rawPath ?: return false
        if (path.isEmpty() || path == "/") return false
        if (path.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return false
        return true
    }

    private fun count(reason: String) {
        synchronized(skipCounts) { skipCounts[reason] = (skipCounts[reason] ?: 0) + 1 }
    }

    companion object {
        const val CURSOR_SCOPE = "mailbox"
        const val MAX_PAGE_BYTES = 4 * 1024 * 1024
        /** One received picture; the same limit as RelayMessagePort, not the 1.2 MB limit for sending. */
        const val MAX_INCOMING_MEDIA_BYTES = 8_000_000
        const val MAX_ATTACHMENT_BYTES = VoipMsWebhook.MAX_BODY_BYTES
        /** Extra time after the announced end, for a phone clock that is somewhat ahead. */
        const val ATTACHMENT_GRACE_SECONDS = 3_600L
        private const val DEFAULT_ATTACHMENT_SECONDS = 3 * 3_600L
        /** Not a phone number, so nothing can be sent to it. */
        const val UNREADABLE_PEER = "mailbox"

        /** Rejection reasons that become a visible unreadable row (#1142). */
        private val UNREADABLE_REJECTIONS = setOf(
            VoipMsWebhook.Reason.BODY_TOO_LARGE,
            VoipMsWebhook.Reason.NOT_JSON,
            VoipMsWebhook.Reason.WRONG_SHAPE,
            VoipMsWebhook.Reason.ID_INVALID,
            VoipMsWebhook.Reason.FROM_MISSING,
        )
        /** Expired; every other failure may pass, also a 401 or 403 from a proxy before the server. */
        private val GONE_STATUSES = setOf(404, 410)
        private val LOCAL_TEST_HOSTS = setOf("127.0.0.1", "localhost")
    }
}
