package org.evensteven.phone.messaging

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Where one line's long texts and pictures come from: the owner's own relay.
 * [token] opens the messages of that one number only; it is not a provider
 * login. [certSha256] is optional: for a relay with its own certificate, only
 * exactly that certificate is accepted.
 */
data class MessageRelayConfig(val url: String, val token: String, val certSha256: String = "") {
    /** HTTPS only. Plain HTTP to this device itself is for JVM tests; Android blocks it anyway. */
    val isUsable: Boolean
        get() {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val safe = uri.scheme == "https" || (uri.scheme == "http" && uri.host == "127.0.0.1")
            return safe && !uri.host.isNullOrBlank() && uri.userInfo == null && token.length >= 32 && token.none { it <= ' ' } &&
                (certSha256.isEmpty() || Regex("[0-9a-f]{64}").matches(certSha256))
        }

    /** Never prints the token. */
    override fun toString(): String = "MessageRelayConfig"
}

/** [ProviderMessagePort] over the relay in tools/voipms-mms-relay. Blocking: off-main-thread only. */
class RelayMessagePort(
    private val config: MessageRelayConfig,
    private val lineDidNorthAmerican: Boolean = false,
) : ProviderMessagePort {

    private class Answer(val code: Int, val body: ByteArray)

    override fun fetch(cursor: String): ProviderFetch = try {
        val answer = request("/v1/messages?after=" + URLEncoder.encode(cursor, "UTF-8"), null, MAX_JSON)
        if (answer.code == 200) RelayMessageJson.page(String(answer.body)) else ProviderFetch.Unavailable("http_${answer.code}")
    } catch (_: IOException) {
        ProviderFetch.Unavailable("network")
    } catch (_: org.json.JSONException) {
        ProviderFetch.Unavailable("bad_answer")
    }

    override fun media(ref: String): ByteArray? {
        if (!Regex("[0-9]+/[0-9]").matches(ref)) return null
        return try {
            request("/v1/media/$ref", null, MAX_MEDIA).takeIf { it.code == 200 }?.body
        } catch (_: IOException) {
            null
        }
    }

    // A removed/cleared token is known before anything leaves: surface an
    // explicit refusal (a FAILED row the user can act on) instead of the
    // uncertain no-answer outcome, which would stay SENDING and repeat
    // forever with a credential that no longer exists. Mirrors
    // VoipMsDirectPort's local refusal for an unusable config.
    override fun send(message: ProviderOutgoing): ProviderSendOutcome {
        if (!config.isUsable) return ProviderSendOutcome.Answered(ProviderStatus.REFUSED, ProviderSendAttempts.RELAY_REFUSED)
        // #1457: an ambiguous recipient must not leave through the relay either.
        VoipMsRecipientGuard.refusal(message.peer, lineDidNorthAmerican)?.let {
            return ProviderSendOutcome.Answered(ProviderStatus.REFUSED, it)
        }
        return try {
        val answer = request("/v1/messages", RelayMessageJson.outgoing(message).toByteArray(), MAX_JSON)
        when (answer.code) {
            // The relay's answer carries the provider's words when it has them.
            200 -> JSONObject(String(answer.body)).let {
                ProviderSendOutcome.Answered(RelayMessageJson.status(it.getString("status")), RelayMessageJson.reason(it))
            }
            // The relay looked at it and did not take it: nothing was sent.
            // Its error field says why: the provider's/relay's own words (#757),
            // byte for byte, never replaced by a fixed category sentence. With
            // no error words the category reason stays so the bubble still says
            // why in plain words (#1145 signature 4).
            // 401 and 403: a bad or expired token or a forbidden line, refused before the
            // message was looked at, so not an uncertain no-answer either.
            // 5xx stays NoAnswer: a gateway/relay crash after handing the
            // message on cannot rule out acceptance, and a REFUSED there
            // would invite a duplicate resend.
            400, 401, 403, 409, 413, 422 -> ProviderSendOutcome.Answered(
                ProviderStatus.REFUSED,
                runCatching { JSONObject(String(answer.body)).optString("error") }.getOrNull().orEmpty()
                    .ifEmpty { if (answer.code == 401 || answer.code == 403) ProviderSendAttempts.RELAY_AUTH_REFUSED else ProviderSendAttempts.RELAY_REFUSED }
            )
            else -> ProviderSendOutcome.NoAnswer
        }
    } catch (_: IOException) {
        ProviderSendOutcome.NoAnswer
    } catch (_: org.json.JSONException) {
        ProviderSendOutcome.NoAnswer
    }
    }

    override fun wakeAt(endpoint: String): Boolean = try {
        request("/v1/push", JSONObject().put("endpoint", endpoint).toString().toByteArray(), MAX_JSON).code == 200
    } catch (_: IOException) {
        false
    }

    private fun request(path: String, body: ByteArray?, maxBytes: Int): Answer {
        if (!config.isUsable) throw IOException("config")
        val connection = URL(config.url.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            if (connection is HttpsURLConnection && config.certSha256.isNotEmpty()) pin(connection, config.certSha256)
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = false // a redirect would carry the token elsewhere
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer ${config.token}")
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            return Answer(code, stream?.use { readAtMost(it, maxBytes) } ?: ByteArray(0))
        } finally {
            connection.disconnect()
        }
    }

    private fun readAtMost(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16_384)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > limit) throw IOException("too_large")
            out.write(buffer, 0, n)
        }
    }

    companion object {
        /** Turns the one-time code into this phone's token. Null: wrong, used or expired code, or no connection. */
        fun pair(offer: RelayPairingOffer): MessageRelayConfig? = try {
            // The code is the only secret so far; the relay ignores the Authorization header here.
            val answer = RelayMessagePort(MessageRelayConfig(offer.url, NO_TOKEN))
                .request("/v1/pair", JSONObject().put("code", offer.code).toString().toByteArray(), MAX_JSON)
            val paired = if (answer.code == 200) JSONObject(String(answer.body)) else null
            paired?.takeIf { it.getString("did") == offer.number }
                ?.let { MessageRelayConfig(offer.url, it.getString("token")) }?.takeIf { it.isUsable }
        } catch (_: IOException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }

        private val NO_TOKEN = "-".repeat(32)
        private const val MAX_JSON = 2_000_000
        private const val MAX_MEDIA = 8_000_000

        /** Exactly one certificate is trusted, so its name does not matter. Stricter than the system list, never an addition to it. */
        private fun pin(connection: HttpsURLConnection, sha256: String) {
            val onlyThis = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                    throw CertificateException("client")

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull() ?: throw CertificateException("none")
                    leaf.checkValidity()
                    val seen = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
                    if (!MessageDigest.isEqual(seen.toByteArray(), sha256.toByteArray())) throw CertificateException("pin")
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            connection.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(onlyThis), null) }.socketFactory
            connection.setHostnameVerifier { _, _ -> true }
        }
    }
}

/** The relay's JSON, apart from the network code. */
internal object RelayMessageJson {
    fun page(json: String): ProviderFetch.Page {
        val root = JSONObject(json)
        return ProviderFetch.Page(
            incoming = root.getJSONArray("messages").objects().map { m ->
                ProviderIncoming(
                    providerId = m.getString("id"),
                    peer = m.getString("peer"),
                    timestampMs = m.getLong("time") * 1000,
                    text = m.getString("text"),
                    media = m.getJSONArray("media").objects().map { ProviderMediaRef(it.getString("ref"), it.getString("type")) },
                )
            },
            statuses = root.getJSONArray("statuses").objects().map { ProviderStatusChange(it.getString("ref"), status(it.getString("status")), reason(it)) },
            cursor = root.getString("cursor"),
            more = root.getBoolean("more"),
        )
    }

    fun outgoing(message: ProviderOutgoing): String = JSONObject()
        .put("ref", message.clientRef)
        .put("to", message.peer)
        .put("text", message.text)
        .apply { if (message.retry) put("retry", true) }
        .put(
            "media",
            JSONArray(
                message.media.map {
                    JSONObject().put("type", it.contentType).put("data", Base64.getEncoder().encodeToString(it.bytes))
                },
            ),
        )
        .toString()

    /** The provider's own words exactly as received: never trimmed, rewritten or cut (#757). */
    fun reason(answer: JSONObject): String = if (answer.isNull("reason")) "" else answer.optString("reason")

    fun status(name: String): ProviderStatus = when (name) {
        "accepted" -> ProviderStatus.ACCEPTED
        "delivered" -> ProviderStatus.DELIVERED
        "refused" -> ProviderStatus.REFUSED
        "unknown" -> ProviderStatus.UNKNOWN
        else -> ProviderStatus.PENDING
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)
}
