package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * App-side ScamCallCheck transport (ES-PEI23 ENGINE spec lines 12/15).
 *
 * Exactly what is sent: one GET https://scamcallcheck.com/api/number/{digits}
 * with the canonical E.164 digits only in the path - no query, no other
 * fields, no body, no external writes. The User-Agent is a fixed app name:
 * Android's default one would also tell the service the phone model and build. Redirects are NOT followed (instanceFollowRedirects=false):
 * a non-200 is simply unavailable. connect/read timeouts 2_000 ms each.
 */
class ScamCallCheckHttpTransport(
    private val baseUrl: String = "https://scamcallcheck.com",
) : ScamCallCheckTransport {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "scc-lookup").apply { isDaemon = true }
    }

    override fun get(digits: String, onResponse: (code: Int, body: String?) -> Unit, recheck: () -> Boolean) {
        executor.execute {
            val response = try {
                fetch(digits, recheck)
            } catch (e: Throwable) { // also an Error, such as no memory for the answer
                -1 to null
            }
            // An uncaught exception on this thread would end the app while a call rings.
            runCatching { onResponse(response.first, response.second) }
                .onFailure { runCatching { android.util.Log.w("ScamCallCheck", "answer_not_used ${it.javaClass.simpleName}") } }
        }
    }

    private fun fetch(digits: String, recheck: () -> Boolean): Pair<Int, String?> {
        // Hostile digits never reach the network: digits-only canonical E.164
        // 8..15 (provider pattern ^[0-9]{8,15}$).
        if (!digits.matches(Regex("[0-9]{8,15}"))) return 400 to null
        // Queue-cancel recheck immediately before the GET: ended/answered call,
        // superseded generation or revoked consent => zero transmission.
        if (!recheck()) return -1 to null
        val connection = URL("$baseUrl/api/number/$digits").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 2_000
            connection.readTimeout = 2_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "EvenSteven (Android)")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) return code to null
            val stream = connection.inputStream ?: return -1 to null
            val bytes = stream.use(::readCapped)
            return code to bytes.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    private fun readCapped(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > MAX_BYTES) throw TooLargeException()
        }
    }

    private class TooLargeException : Exception()

    companion object {
        private const val MAX_BYTES = 64 * 1024
    }
}
