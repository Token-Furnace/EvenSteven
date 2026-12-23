package org.evensteven.phone.network

import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.json.JSONObject

/** Where a line gets short-lived TURN logins (tools/turn-login). [toString] never prints the token. */
data class TurnLoginService(val url: String, val deviceToken: String) {
    override fun toString(): String = "TurnLoginService"
}

/**
 * The line's login service, or null when it has an ordinary TURN login. An https:// address in
 * the TURN user name is the service, and the TURN password is then this phone's token for it.
 */
val SipAccount.turnLoginService: TurnLoginService?
    get() {
        val url = turnRelayUsername.trim()
        if (mediaRelayPolicy != MediaRelayPolicy.RELAY_ONLY || !url.startsWith("https://", ignoreCase = true)) return null
        return TurnLoginService(url, turnRelayPassword.trim())
    }

/** A TURN login; only in memory. [toString] never prints it. */
data class TurnLogin(val username: String, val credential: String, val ttlMs: Long) {
    override fun toString(): String = "TurnLogin"
}

/**
 * Issue #53: keeps a fresh TURN login per service. [current] never blocks: it answers with what
 * is there and renews in the background once a quarter of the lifetime is used, so a call starts
 * with most of it left. A running call keeps the login it started with.
 */
class TurnLoginSource(
    private val onNewLogin: (TurnLoginService) -> Unit,
    private val executor: Executor = Executors.newSingleThreadExecutor { Thread(it, "turn-login").apply { isDaemon = true } },
    private val now: () -> Long = SystemClock::elapsedRealtime, // also counts sleep, ignores clock changes
    private val fetch: (TurnLoginService) -> TurnLogin = ::fetchTurnLogin,
) {
    private class Entry(val login: TurnLogin?, val since: Long, val nextTry: Long)

    private val lock = Any()
    private val entries = HashMap<TurnLoginService, Entry>()
    private val fetching = HashSet<TurnLoginService>()

    fun current(account: SipAccount): TurnLogin? = account.turnLoginService?.let(::current)

    private fun current(service: TurnLoginService): TurnLogin? {
        val login: TurnLogin?
        val renew: Boolean
        synchronized(lock) {
            val entry = entries[service]
            login = entry?.login?.takeIf { now() - entry.since < it.ttlMs }
            renew = (entry == null || now() >= entry.nextTry) && fetching.add(service)
        }
        if (renew) executor.execute { renew(service) }
        return login
    }

    private fun renew(service: TurnLoginService) {
        val asked = now()
        val login = runCatching { fetch(service) }.getOrNull()
        synchronized(lock) {
            entries[service] = if (login != null) {
                Entry(login, asked, asked + login.ttlMs / 4)
            } else {
                Entry(entries[service]?.login, entries[service]?.since ?: asked, now() + RETRY_MS)
            }
            fetching.remove(service)
        }
        if (login != null) runCatching { onNewLogin(service) }
    }

    private companion object {
        const val RETRY_MS = 60_000L
    }
}

private const val MAX_ANSWER = 8_192

/** Blocking. Throws on anything but a complete login; the message never holds the token or the answer. */
internal fun fetchTurnLogin(service: TurnLoginService): TurnLogin {
    if (URI(service.url).scheme?.lowercase() != "https") throw IOException("not https")
    val connection = URL(service.url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.instanceFollowRedirects = false // a redirect would carry the token elsewhere
        connection.useCaches = false
        connection.requestMethod = "POST"
        connection.setRequestProperty("Authorization", "Bearer ${service.deviceToken}")
        connection.setRequestProperty("User-Agent", "EvenSteven")
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(0)
        connection.outputStream.close()
        if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
        val answer = connection.inputStream.use { stream ->
            val buffer = ByteArray(MAX_ANSWER)
            var size = 0
            while (size < buffer.size) {
                val n = stream.read(buffer, size, buffer.size - size)
                if (n < 0) break
                size += n
            }
            String(buffer, 0, size, Charsets.UTF_8)
        }
        return parseTurnLogin(answer)
    } finally {
        connection.disconnect()
    }
}

internal fun parseTurnLogin(answer: String): TurnLogin {
    val json = runCatching { JSONObject(answer) }.getOrNull() ?: throw IOException("bad answer")
    val login = TurnLogin(json.optString("username"), json.optString("credential"), json.optLong("ttl") * 1000)
    if (login.username.isEmpty() || login.credential.isEmpty() || login.ttlMs !in 60_000..172_800_000) {
        throw IOException("bad answer")
    }
    return login
}
