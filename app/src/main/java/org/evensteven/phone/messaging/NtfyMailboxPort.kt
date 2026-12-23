package org.evensteven.phone.messaging

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/** The only I/O of [NtfyMailboxPort]: one GET, at most [maxBytes] bytes; null on any failure, redirect or non-200. */
interface MailboxHttp {
    fun get(url: String, maxBytes: Int): ByteArray?
}

/** Default JVM implementation: HTTPS only (plain HTTP only to this device for tests), redirects off, bounded read. */
object UrlConnectionMailboxHttp : MailboxHttp {
    private val LOCAL_TEST_HOSTS = setOf("127.0.0.1", "localhost")

    override fun get(url: String, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        if (url.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val safe = uri.scheme?.equals("https", ignoreCase = true) == true ||
            (uri.scheme?.equals("http", ignoreCase = true) == true && uri.host in LOCAL_TEST_HOSTS)
        if (!safe || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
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
            if (code != 200) return null
            if (connection.contentLengthLong > maxBytes) return null
            connection.inputStream.use { readAtMost(it, maxBytes) }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readAtMost(stream: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > limit) return null
            out.write(buffer, 0, n)
        }
    }
}

/**
 * The voip.ms webhook mailbox: an ntfy topic that belongs to the app, read as
 * a [ProviderMessagePort]. ntfy stores every post to the topic; this port
 * polls it with `since=`, fetches over-long bodies from the same ntfy server
 * only, checks each body with [VoipMsWebhook] and fetches pictures from
 * voip.ms. It never sends. Blocking: off-main-thread only.
 */
class NtfyMailboxPort(
    private val topicUrl: String,
    private val lineNumber: String,
    private val http: MailboxHttp = UrlConnectionMailboxHttp,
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
        val since = if (cursor.isEmpty()) "all" else URLEncoder.encode(cursor, "UTF-8")
        val url = "$base/json?poll=1&since=$since"
        val page = try {
            http.get(url, MAX_PAGE_BYTES)
        } catch (_: Throwable) {
            null
        } ?: return ProviderFetch.Unavailable("mailbox_unreachable")

        val incoming = mutableListOf<ProviderIncoming>()
        val seen = HashSet<String>()
        var lastId = cursor
        for (rawLine in String(page, Charsets.UTF_8).split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val entry = runCatching { JSONObject(line) }.getOrNull()
            if (entry == null) {
                count("line_not_json")
                continue
            }
            if (entry.opt("event") != "message") continue
            val id = entry.opt("id") as? String
            if (!id.isNullOrEmpty()) lastId = id
            val body = bodyOf(entry) ?: continue
            when (val result = VoipMsWebhook.check(body, lineNumber)) {
                is VoipMsWebhook.Result.Accepted -> {
                    if (seen.add(result.incoming.providerId)) incoming += result.incoming else count("duplicate")
                }
                is VoipMsWebhook.Result.Rejected -> count("rejected_" + result.reason.name.lowercase())
            }
        }
        return ProviderFetch.Page(incoming, emptyList(), lastId, more = false)
    }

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

    /** Counts of skipped mailbox items by fixed reason; never message content. */
    fun skipCounts(): Map<String, Int> = synchronized(skipCounts) { skipCounts.toMap() }

    private fun bodyOf(entry: JSONObject): String? {
        val attachment = entry.opt("attachment")
        if (attachment != null && attachment != JSONObject.NULL) {
            if (attachment !is JSONObject) {
                count("attachment_invalid")
                return null
            }
            val url = attachment.opt("url") as? String
            if (url == null) {
                count("attachment_invalid")
                return null
            }
            val size = (attachment.opt("size") as? Number)?.toString()?.toLongOrNull()
            if (size == null || size < 0) {
                count("attachment_invalid")
                return null
            }
            if (size > MAX_ATTACHMENT_BYTES) {
                count("attachment_too_large")
                return null
            }
            if (!sameServer(url)) {
                count("attachment_foreign")
                return null
            }
            val bytes = try {
                http.get(url, MAX_ATTACHMENT_BYTES)
            } catch (_: Throwable) {
                null
            }
            if (bytes == null) {
                count("attachment_unreachable")
                return null
            }
            if (bytes.size > MAX_ATTACHMENT_BYTES) {
                count("attachment_too_large")
                return null
            }
            return String(bytes, Charsets.UTF_8)
        }
        val message = entry.opt("message")
        if (message is String) return message
        count("message_missing")
        return null
    }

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
        const val MAX_PAGE_BYTES = 4 * 1024 * 1024
        /** One received picture; the same limit as RelayMessagePort, not the 1.2 MB limit for sending. */
        const val MAX_INCOMING_MEDIA_BYTES = 8_000_000
        const val MAX_ATTACHMENT_BYTES = VoipMsWebhook.MAX_BODY_BYTES
        private val LOCAL_TEST_HOSTS = setOf("127.0.0.1", "localhost")
    }
}
