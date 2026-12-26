package org.evensteven.phone.screening

import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * PhoneBlock account verification (issue #1365). Only [verifyKey] is used here:
 * it confirms that a key works before it is stored.
 *
 * The key is sent only as `Authorization: Bearer <token>` and is never logged,
 * never copied into a result or error message, and never included in a thrown
 * exception that this class surfaces. Network failures fail closed; the
 * `/api/test` endpoint answers plain `ok`, so any other body fails closed.
 */
class PhoneBlockClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val userAgent: String = USER_AGENT,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    private val open: (String) -> HttpURLConnection = { url ->
        (URL(url).openConnection() as HttpsURLConnection)
    },
) {

    sealed interface Result {
        /** The key was accepted. [userName] is always null: `/api/test` reports no account name. */
        data class Ok(val authenticated: Boolean, val userName: String?) : Result

        /** The server rejected the key (HTTP 401). */
        data object Invalid : Result

        /** The key could not be verified because the network failed. */
        data class Network(val message: String) : Result

        /** The key could not be verified (bad response, rate limit, server error). */
        data class Error(val message: String) : Result
    }

    /**
     * Checks [token] against `GET /api/test`. Success requires HTTP 200 with a
     * body that trims to `ok`; anything else fails closed. The token is placed
     * only in the Authorization header. Returns [Result.Invalid] for HTTP 401,
     * a backoff note for HTTP 429, and fail-closed [Result.Error] otherwise.
     */
    fun verifyKey(token: String): Result {
        val connection = try {
            open(endpoint(TEST_PATH))
        } catch (e: Exception) {
            logWarn("phoneblock_connect_open_failed")
            return Result.Network("Could not reach PhoneBlock.")
        }
        try {
            connection.requestMethod = "GET"
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false

            val code = try {
                connection.responseCode
            } catch (e: IOException) {
                logWarn("phoneblock_connect_failed")
                return Result.Network("Could not reach PhoneBlock.")
            }

            val body = readBodyQuietly(connection, code)
            return when (code) {
                200 -> {
                    if (isOkBody(body)) Result.Ok(authenticated = true, userName = null)
                    else Result.Error("PhoneBlock returned an unreadable response.")
                }
                401 -> Result.Invalid
                429 -> {
                    val wait = backoffNote(connection)
                    Result.Error(if (wait != null) "Too many attempts. Try again $wait." else "Too many attempts. Try again later.")
                }
                in 400..499 -> Result.Error("PhoneBlock rejected the request.")
                in 500..599 -> Result.Error("PhoneBlock is unavailable right now.")
                else -> Result.Error("PhoneBlock returned an unexpected response.")
            }
        } catch (e: Exception) {
            // Never surface the exception message: it may come from a layer that
            // echoes request details. Log a constant token only.
            logWarn("phoneblock_connect_error")
            return Result.Error("Could not verify the key.")
        } finally {
            try {
                connection.disconnect()
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    internal fun endpoint(path: String): String = baseUrl.trimEnd('/') + path

    /** `/api/test` answers plain `ok` on success; accept it trimmed, fail closed on anything else. */
    private fun isOkBody(body: String?): Boolean = body?.trim() == "ok"

    private fun readBodyQuietly(connection: HttpURLConnection, code: Int): String? {
        return try {
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.take(MAX_BODY_CHARS)
        } catch (_: Exception) {
            null
        }
    }

    private fun backoffNote(connection: HttpURLConnection): String? {
        val value = connection.getHeaderField("Retry-After")?.trim() ?: return null
        val seconds = value.toLongOrNull() ?: return null
        if (seconds <= 0) return null
        return if (seconds == 1L) "in 1 second" else "in $seconds seconds"
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://phoneblock.net/phoneblock/api"
        const val TEST_PATH = "/test"
        const val USER_AGENT = "EvenSteven/1.0.0 (Android)"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 10_000
        private const val TAG = "PhoneBlock"
        private const val MAX_BODY_CHARS = 8_192

        private fun logWarn(token: String) {
            try {
                Log.w(TAG, token)
            } catch (_: RuntimeException) {
                // Android Log stubs throw in host JVM tests; the constant token is still the only message.
            }
        }
    }
}
