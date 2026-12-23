package org.evensteven.phone.messaging

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * One voip.ms "SMS/MMS Webhook URL (3CX)" post, as it arrives inside an ntfy
 * message. voip.ms signs nothing, so every field is checked before a post
 * becomes a [ProviderIncoming]. Rejection reasons are fixed names and carry
 * no message text, number or link.
 */
object VoipMsWebhook {
    const val MAX_BODY_BYTES = 64 * 1024
    const val MAX_TEXT_BYTES = 2048 * 4
    const val MAX_MEDIA = ProviderSendPolicy.MAX_MEDIA

    /** Relay ids are the bare voip.ms digits; the prefix keeps this source apart. */
    const val PROVIDER_ID_PREFIX = "mailbox:"

    enum class Reason {
        BODY_TOO_LARGE,
        NOT_JSON,
        WRONG_SHAPE,
        WRONG_EVENT,
        ID_INVALID,
        FROM_MISSING,
        TO_MISMATCH,
        MEDIA_INVALID,
        TOO_MANY_MEDIA,
        TEXT_TOO_LARGE,
    }

    sealed class Result {
        data class Accepted(val incoming: ProviderIncoming) : Result()
        data class Rejected(val reason: Reason) : Result()
    }

    fun parse(body: String, lineNumber: String): ProviderIncoming? =
        (check(body, lineNumber) as? Result.Accepted)?.incoming

    fun check(body: String, lineNumber: String): Result {
        if (body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) return Result.Rejected(Reason.BODY_TOO_LARGE)
        val root = try {
            JSONObject(body)
        } catch (_: Throwable) {
            return Result.Rejected(Reason.NOT_JSON)
        }
        return try {
            checkRoot(root, lineNumber)
        } catch (_: Throwable) {
            Result.Rejected(Reason.WRONG_SHAPE)
        }
    }

    /** The one media link rule: https, host voip.ms only, no user-info or port, path under /media/. */
    fun isAllowedMediaUrl(raw: String): Boolean {
        if (raw.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!uri.isAbsolute || uri.isOpaque) return false
        if (uri.scheme?.equals("https", ignoreCase = true) != true) return false
        if (uri.rawUserInfo != null || uri.userInfo != null) return false
        if (uri.port != -1) return false
        val authority = uri.rawAuthority ?: return false
        if (!authority.equals("voip.ms", ignoreCase = true)) return false
        if (uri.host?.equals("voip.ms", ignoreCase = true) != true) return false
        val path = uri.rawPath ?: return false
        if (!path.startsWith("/media/")) return false
        // RFC 3986 section 6.2.2.2: %2e is the same as '.', so dot segments are looked for after decoding too.
        val decoded = uri.path ?: return false
        if ('\\' in decoded) return false
        if ((path.split('/') + decoded.split('/')).any { it == "." || it == ".." }) return false
        return true
    }

    private fun checkRoot(root: JSONObject, lineNumber: String): Result {
        val data = root.opt("data") as? JSONObject ?: return Result.Rejected(Reason.WRONG_SHAPE)
        if (data.opt("event_type") != "message.received") return Result.Rejected(Reason.WRONG_EVENT)
        val payload = data.opt("payload") as? JSONObject ?: return Result.Rejected(Reason.WRONG_SHAPE)

        val id = idOf(payload.opt("id")) ?: return Result.Rejected(Reason.ID_INVALID)

        val from = payload.opt("from") as? JSONObject ?: return Result.Rejected(Reason.FROM_MISSING)
        val peer = from.opt("phone_number") as? String
        if (peer.isNullOrBlank()) return Result.Rejected(Reason.FROM_MISSING)

        val to = payload.opt("to") as? JSONArray ?: return Result.Rejected(Reason.WRONG_SHAPE)
        val wanted = NanpNumber.digits(lineNumber) ?: return Result.Rejected(Reason.TO_MISMATCH)
        var addressedToLine = false
        for (i in 0 until to.length()) {
            val entry = to.opt(i) as? JSONObject ?: continue
            val number = entry.opt("phone_number") as? String ?: continue
            if (NanpNumber.digits(number) == wanted) {
                addressedToLine = true
                break
            }
        }
        if (!addressedToLine) return Result.Rejected(Reason.TO_MISMATCH)

        val rawText = payload.opt("text")
        val text = when {
            rawText == null || rawText == JSONObject.NULL -> ""
            rawText is String -> rawText
            else -> return Result.Rejected(Reason.WRONG_SHAPE)
        }
        if (text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) return Result.Rejected(Reason.TEXT_TOO_LARGE)

        val rawMedia = payload.opt("media")
        val media = mutableListOf<ProviderMediaRef>()
        when {
            rawMedia == null || rawMedia == JSONObject.NULL -> Unit
            rawMedia !is JSONArray -> return Result.Rejected(Reason.WRONG_SHAPE)
            rawMedia.length() > MAX_MEDIA -> return Result.Rejected(Reason.TOO_MANY_MEDIA)
            else -> for (i in 0 until rawMedia.length()) {
                val entry = rawMedia.opt(i) as? JSONObject ?: return Result.Rejected(Reason.MEDIA_INVALID)
                val url = entry.opt("url") as? String ?: return Result.Rejected(Reason.MEDIA_INVALID)
                if (!isAllowedMediaUrl(url)) return Result.Rejected(Reason.MEDIA_INVALID)
                media += ProviderMediaRef(url, mediaContentType(url))
            }
        }

        return Result.Accepted(
            ProviderIncoming(
                providerId = PROVIDER_ID_PREFIX + id,
                peer = peer,
                timestampMs = timestampMs(payload.opt("received_at")),
                text = text,
                media = media,
            ),
        )
    }

    private fun idOf(value: Any?): String? {
        val raw = when (value) {
            is String -> value
            is Number -> value.toString()
            else -> return null
        }
        return raw.takeIf { DIGITS_ONLY.matches(it) }
    }

    private fun timestampMs(value: Any?): Long {
        val text = (value as? String)?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        return runCatching { Instant.parse(text).toEpochMilli() }
            .recoverCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
            .recoverCatching { LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli() }
            .getOrDefault(0L)
    }

    private fun mediaContentType(url: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            else -> "application/octet-stream"
        }
    }

    private val DIGITS_ONLY = Regex("[0-9]{1,20}")
}
