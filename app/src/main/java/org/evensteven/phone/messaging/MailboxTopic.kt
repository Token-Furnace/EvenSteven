package org.evensteven.phone.messaging

import java.security.SecureRandom
import java.net.URI
import java.util.Base64

/** The app's own ntfy topic for the voip.ms webhook mailbox, and the address pasted at voip.ms. */
object MailboxTopic {
    private const val TOPIC_BYTES = 16 // 128 random bits; base64url without padding is always 22 chars
    private val TOPIC = Regex("[A-Za-z0-9_-]{1,64}")

    fun newTopic(random: SecureRandom): String {
        val bytes = ByteArray(TOPIC_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** An https address with host and optional port only: no path, query, fragment or user-info. Null when not usable. */
    fun url(server: String, topic: String): String? {
        if (!TOPIC.matches(topic)) return null
        if (server.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(server) }.getOrNull() ?: return null
        if (!uri.isAbsolute || uri.isOpaque) return null
        if (uri.scheme?.equals("https", ignoreCase = true) != true) return null
        if (uri.rawUserInfo != null || uri.userInfo != null) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        if (!uri.rawPath.isNullOrEmpty()) return null
        val host = uri.host ?: return null
        if (host.isBlank()) return null
        val port = uri.port
        if (port == 0 || port > 65535) return null
        val authority = uri.rawAuthority ?: return null
        val expected = if (port == -1) host else "$host:$port"
        if (!authority.equals(expected, ignoreCase = true)) return null
        val shownHost = host.lowercase()
        val shown = if (port == -1) shownHost else "$shownHost:$port"
        return "https://$shown/$topic"
    }
}
