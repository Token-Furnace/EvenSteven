package org.evensteven.phone.push

import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom

enum class PushMode {
    UNIFIED_PUSH,
    DIRECT_NTFY
}

/**
 * How incoming calls wake the phone, chosen by the user in settings.
 * [GOOGLE] is never offered: this tree has no Google push transport
 * (zero-GMS), so the choice stays UNAVAILABLE.
 */
enum class PushWakeChoice {
    ALWAYS_ON,
    UNIFIED_PUSH,
    NTFY,
    GOOGLE;

    companion object {
        /** The choice implied by the legacy pushEnabled/pushMode pair when no explicit choice is stored. */
        fun fromLegacy(pushEnabled: Boolean, mode: PushMode): PushWakeChoice = when {
            !pushEnabled -> ALWAYS_ON
            mode == PushMode.DIRECT_NTFY -> NTFY
            else -> UNIFIED_PUSH
        }
    }
}

data class PushDistributorInfo(
    val packageName: String,
    val label: String
)

/**
 * Runtime status of the push connection.
 *
 * lastWakeOk=false indicates the SIP foreground-service start did not reach
 * the foreground: denied at dispatch, or a terminal in-service failure
 * reported after the service's own retries were exhausted.
 * lastWakeError contains a short category such as fgs_start_denied or
 * fgs_start_failed (never endpoint or message content).
 */
data class PushRuntimeState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val endpointUrl: String = "",
    val statusDetail: String = "",
    val lastWakeAtMs: Long = 0L,
    val lastWakeOk: Boolean = true,
    val lastWakeError: String = ""
)

object PushConfigHelper {

    private val secureRandom = SecureRandom()
    private val topicRegex = Regex("[^A-Za-z0-9._-]")

    /**
     * Normalizes a user-provided ntfy server URL to `https://host[:port][/basePath]` (no trailing slash).
     * Returns empty string if the URL is blank or invalid.
     */
    fun normalizeNtfyServerUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains("://") -> return ""
            else -> "https://$trimmed"
        }
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase() ?: return ""
        if (scheme != "http" && scheme != "https") return ""
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) return ""
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val pathPart = uri.rawPath.orEmpty().trimEnd('/')
        return "$scheme://$host$portPart$pathPart"
    }

    /**
     * Keeps only URL-safe topic characters `[A-Za-z0-9._-]`.
     */
    fun sanitizeNtfyTopic(raw: String): String =
        raw.trim()
            .substringBefore('?')
            .substringBefore('#')
            .replace(topicRegex, "")
            .take(64)

    /**
     * Generates a high-entropy random ntfy topic name (e.g. `evensteven-a1b2c3d4e5f67890`).
     */
    fun generateRandomTopic(): String {
        val bytes = ByteArray(8)
        secureRandom.nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "evensteven-$hex"
    }

    /**
     * Builds the HTTP POST publish URL that a SIP PBX (Asterisk/Kamailio) should call to wake this device.
     */
    fun buildDirectNtfyEndpoint(serverUrl: String, topic: String): String {
        val normServer = normalizeNtfyServerUrl(serverUrl)
        val cleanTopic = sanitizeNtfyTopic(topic)
        if (normServer.isEmpty() || cleanTopic.isEmpty()) return ""
        return "$normServer/$cleanTopic"
    }

    /**
     * Builds the SSE subscription URL (`<server>/<topic>/sse`) used by DirectNtfyClient.
     */
    fun buildDirectNtfySseUrl(serverUrl: String, topic: String): String {
        val endpoint = buildDirectNtfyEndpoint(serverUrl, topic)
        return if (endpoint.isEmpty()) "" else "$endpoint/sse"
    }

    /**
     * Builds RFC 8599 SIP Contact URI parameters (`pn-provider=unifiedpush;pn-prid=<encoded>`)
     * so compatible SIP registrars / proxies (Kamailio, Flexisip, Asterisk scripts) can extract
     * the push endpoint directly from the SIP REGISTER Contact header.
     */
    fun buildRfc8599ContactUriParams(endpointUrl: String): String {
        val clean = endpointUrl.trim()
        if (clean.isEmpty()) return ""
        val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        return "pn-provider=unifiedpush;pn-prid=$encoded"
    }

    /**
     * True when direct-ntfy push is enabled: the SIP foreground service must
     * stay alive to keep the SSE stream. Single predicate shared by the service
     * lifecycle adapter and `BootReceiver`.
     */
    fun isDirectPushEnabled(pushEnabled: Boolean, mode: PushMode): Boolean =
        pushEnabled && mode == PushMode.DIRECT_NTFY
}
