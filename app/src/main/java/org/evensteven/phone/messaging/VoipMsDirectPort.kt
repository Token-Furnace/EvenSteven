package org.evensteven.phone.messaging

import org.evensteven.phone.messaging.ProviderSendAttempts
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * The voip.ms "SMS/MMS Webhook URL (3CX)" sending address, used directly: the
 * app user's own token opens exactly this one line's messages ([token] is not
 * a provider login). There is no fetch side here: voip.ms calls the DID's
 * webhook itself, and the token alone cannot read messages, so receiving stays
 * on the relay or webhook paths.
 *
 * voip.ms' answer says only whether it took the message ("sent"), never
 * whether it arrived, so [ProviderStatus.ACCEPTED] is the ceiling here and
 * DELIVERED is never reported from this address. The provider also gives no
 * reason when it refuses, and it takes even impossible numbers as "sent", so
 * everything checkable is checked before the request leaves.
 */
data class VoipMsDirectConfig(val token: String, val from: String = "") {
    /** The number this line sends from; voip.ms needs "SMS/MMS Webhook URL (3CX)" on in its DID settings. */
    val sendFrom: String?
        get() = NanpNumber.digits(from)?.let { "+1$it" }

    val isUsable: Boolean
        get() = token.isNotBlank() && token.none { it <= ' ' } && sendFrom != null

    /** Never prints the token or the number. */
    override fun toString(): String = "VoipMsDirectConfig"
}

/** [ProviderMessagePort] straight to voip.ms' 3CX address. Blocking: off-main-thread only. */
class VoipMsDirectPort(
    private val config: VoipMsDirectConfig,
    private val endpoint: String = DEFAULT_ENDPOINT,
    private val readTimeoutMs: Int = 60_000,
) : ProviderMessagePort {
    init {
        require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: throw IllegalArgumentException("endpoint must be a URL")
        val safe = uri.scheme == "https" || (uri.scheme == "http" && uri.host in LOCAL_TEST_HOSTS)
        require(safe) { "endpoint must be https" }
    }

    private class Answer(val code: Int, val body: ByteArray)

    /**
     * Outcomes by clientRef, for the life of this port (one process): voip.ms'
     * 3CX address has no reference field, so the provider cannot keep the
     * port's promise itself. A repeat of the same clientRef is answered from
     * here WITHOUT a second request, whatever the first outcome was. The cache
     * dies with the process: after an app restart the same reference may leave
     * again, and the caller must not repeat it before then.
     */
    private val outcomes = ConcurrentHashMap<String, ProviderSendOutcome>()

    override fun fetch(cursor: String): ProviderFetch = ProviderFetch.Unavailable("direct_no_fetch")

    override fun media(ref: String): ByteArray? = null

    // wakeAt stays the interface default: this address cannot wake the phone.
    // voip.ms has no reference field: a NoAnswer may have left, never retry it.
    override val retriesNoAnswer: Boolean get() = false

    override fun send(message: ProviderOutgoing): ProviderSendOutcome = synchronized(outcomes) {
        outcomes[message.clientRef] ?: sendOnce(message).also { outcomes[message.clientRef] = it }
    }

    private fun sendOnce(message: ProviderOutgoing): ProviderSendOutcome {
        refuseLocally(message)?.let { return it }
        return sendRequest(message)
    }

    /**
     * voip.ms refuses without a reason and charges even for messages it takes,
     * so every checkable limit is checked here, before any request. Null: the
     * request may leave. Refused: nothing was sent, locally.
     */
    private fun refuseLocally(message: ProviderOutgoing): ProviderSendOutcome.Answered? {
        if (!config.isUsable) return refused(SETUP)
        VoipMsRecipientGuard.refusal(message.peer, lineDidNorthAmerican = config.sendFrom != null)?.let { return refused(it) }
        if (NanpNumber.digits(message.peer) == null) return refused(NUMBER)
        val limit = if (message.media.isEmpty()) TEXT_WITHOUT_PICTURE else ProviderSendPolicy.MAX_TEXT
        if (message.text.length > limit) return refused(if (message.media.isEmpty()) LONG else LONG_WITH_PICTURE)
        if (message.media.size > ProviderSendPolicy.MAX_MEDIA) return refused(PICTURES)
        if (message.media.any { it.bytes.size > MAX_MEDIA_BYTES_PER_FILE }) return refused(PICTURES)
        if (message.media.sumOf { it.bytes.size.toLong() } > ProviderSendPolicy.MAX_MEDIA_BYTES) return refused(PICTURES)
        if (message.media.any { mediaMime(it.contentType) == null }) return refused(PICTURES)
        return null
    }

    private fun refused(reason: String) = ProviderSendOutcome.Answered(ProviderStatus.REFUSED, reason)

    private fun sendRequest(message: ProviderOutgoing): ProviderSendOutcome {
        val from = config.sendFrom ?: return refused(SETUP)
        val digits = NanpNumber.digits(message.peer) ?: return refused(NUMBER)
        val to = "+1$digits"
        return try {
            val answer = request(json(message, from, to).toByteArray(Charsets.UTF_8))
            val authRefusal = answer.code == 401 || answer.code == 403
            when (val status = statusOf(answer)) {
                ProviderStatus.ACCEPTED -> ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED)
                ProviderStatus.REFUSED -> refused(if (authRefusal) ProviderSendAttempts.SEND_ERROR else REFUSED_NO_REASON)
                else -> ProviderSendOutcome.NoAnswer // malformed, or an answer this port does not understand
            }
        } catch (_: IOException) {
            ProviderSendOutcome.NoAnswer // timeout, lost connection, answer too large: unknown, never retried here
        } catch (_: org.json.JSONException) {
            ProviderSendOutcome.NoAnswer // unreadable answer
        }
    }

    /**
     * voip.ms answers HTTP 200 even when it refused, so only the payload
     * decides; anything else (also HTTP 200 with other content) is no answer.
     */
    private fun statusOf(answer: Answer): ProviderStatus? {
        // Definitively refused before the message was accepted (bad token /
        // forbidden line): nothing was sent, so surface REFUSED instead of
        // the uncertain neutral outcome. Other non-200 codes (5xx gateways)
        // stay no-answer: acceptance cannot be ruled out there.
        if (answer.code == 401 || answer.code == 403) return ProviderStatus.REFUSED
        if (answer.code != 200) return null
        val root = JSONObject(String(answer.body, Charsets.UTF_8))
        val data = root.optJSONObject("data") ?: return null
        val payload = data.optJSONObject("payload")
        val event = data.optString("eventType").orEmpty()
        // voip.ms puts the answer in payload.status when it refuses and in payload.to.status when it accepts.
        val status = payload?.optString("status").orEmpty()
            .ifEmpty { payload?.optJSONObject("to")?.optString("status").orEmpty() }
        return when {
            status == "sent" -> ProviderStatus.ACCEPTED // the provider took it; never DELIVERED from here
            status in refusedStatuses -> ProviderStatus.REFUSED
            status.isEmpty() && event in refusedEvents -> ProviderStatus.REFUSED
            else -> null
        }
    }

    private fun json(message: ProviderOutgoing, from: String, to: String): String {
        val root = JSONObject()
            .put("from", from)
            .put("to", to)
            .put("text", message.text)
        if (message.media.isNotEmpty()) {
            root.put(
                "media_urls",
                JSONArray(message.media.map { "data:${mediaMime(it.contentType) ?: error("unreachable")};base64,${Base64.getEncoder().encodeToString(it.bytes)}" }),
            )
        }
        return root.toString()
    }

    private fun request(body: ByteArray): Answer {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false // a redirect would carry the token elsewhere
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer ${config.token}")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            return Answer(code, stream?.use { readAtMost(it, MAX_ANSWER) } ?: ByteArray(0))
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
        /** https, normal certificate check, no pinning: voip.ms' own certificate is the one to trust. */
        private const val DEFAULT_ENDPOINT = "https://voip.ms/api/3cx/msg"
        /** Plain HTTP only to this device itself is for JVM tests; Android blocks it anyway. */
        private val LOCAL_TEST_HOSTS = setOf("127.0.0.1", "localhost")
        private const val TEXT_WITHOUT_PICTURE = 160
        private const val SETUP = "This line's sending token or DID number is missing or invalid."
        private const val LONG = "Over 160 characters without pictures needs this line's message server, and none is paired on this line."
        private const val LONG_WITH_PICTURE = "This text is too long to send with a picture. Nothing was sent."
        private const val NUMBER = "This is not a full US or Canadian phone number. Nothing was sent."
        private const val PICTURES = "Too many pictures, or one is too large or of a type that cannot be sent. Nothing was sent."

        /** voip.ms refused and said nothing; this is our sentence, not its words. */
        const val REFUSED_NO_REASON =
            "voip.ms refused this message and gives no reason. Check the token and that 'SMS/MMS Webhook URL (3CX)' is on for this number."

        /**
         * True when [reason] is one of the fixed sentences EvenSteven itself wrote:
         * a local refusal, the wordless voip.ms sentinel, or a recipient guard
         * category. The provider said none of these, so they are never copied as
         * the provider's words.
         */
        fun isEvenStevenSentence(reason: String) =
            reason in setOf(
                SETUP, LONG, LONG_WITH_PICTURE, NUMBER, PICTURES, REFUSED_NO_REASON,
                AMBIGUOUS_COUNTRY, UNASSIGNED_AREA, NO_LINE_COUNTRY, FOREIGN_NATIONAL_SHAPE
            )

        private const val MAX_MEDIA_BYTES_PER_FILE = 1_300_000
        private const val MAX_ANSWER = 4_000_000 // the answer echoes the pictures back

        private val refusedStatuses = setOf("failed", "sending_failed")
        private val refusedEvents = setOf("message.sending_failed", "message.failed")

        /** #1457: fixed categories for a recipient this line must not target. Never a number or an address. */
        const val AMBIGUOUS_COUNTRY =
            "This number could belong to more than one country, so nothing was sent. Send the full international form, + and the country code first."
        const val UNASSIGNED_AREA =
            "This area code is not in use in North America, so nothing was sent. Send the full international form, + and the country code first."
        const val NO_LINE_COUNTRY =
            "This line cannot tell which country this national number belongs to, so nothing was sent. Send the full international form, + and the country code first."
        const val FOREIGN_NATIONAL_SHAPE =
            "This is not a full US or Canadian phone number. Nothing was sent."

        /** voip.ms takes JPG, GIF, PNG, MP3, WAV, MIDI, MP4, 3GP only; null: not sendable. */
        private fun mediaMime(contentType: String): String? {
            val t = contentType.trim().lowercase()
            if (t.isEmpty()) return null
            if ('/' in t) return ALLOWED_MIME[t] // a declared mime must be one voip.ms reads, spellings canonicalised
            return BARE_MIME[t]
        }

        private val ALLOWED_MIME = mapOf(
            "image/jpeg" to "image/jpeg", "image/jpg" to "image/jpeg", "image/pjpeg" to "image/jpeg",
            "image/gif" to "image/gif", "image/png" to "image/png",
            "audio/mpeg" to "audio/mpeg", "audio/mp3" to "audio/mpeg", "audio/x-mpeg" to "audio/mpeg",
            "audio/wav" to "audio/wav", "audio/x-wav" to "audio/wav", "audio/wave" to "audio/wav",
            "audio/midi" to "audio/midi", "audio/x-midi" to "audio/midi", "audio/mid" to "audio/midi",
            "video/mp4" to "video/mp4", "audio/mp4" to "audio/mp4",
            "video/3gpp" to "video/3gpp", "video/3gp" to "video/3gpp",
        )
        private val BARE_MIME = mapOf(
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "png" to "image/png",
            "mp3" to "audio/mpeg", "wav" to "audio/wav", "midi" to "audio/midi", "mid" to "audio/midi",
            "mp4" to "video/mp4", "3gp" to "video/3gpp", "3gpp" to "video/3gpp",
        )
    }
}

/**
 * #1457 send guard: never infer +1 solely from the digit pattern.
 *
 * A recipient this line would rewrite to "+1<digits>" may leave only when it is
 * unambiguous: an explicit +1 North American form, or a bare national number
 * attributable to the line's North-American numbering (trusted line context,
 * assigned NANP area code, NANP shape) that is not also a foreign national
 * form. Attribution is read-only from screening-core's CountryGroup
 * NORTH_AMERICA/CARIBBEAN area lists and CallerCountry; screening-core itself is
 * never edited here.
 *
 * Null: the recipient may leave as before. A fixed category: refuse locally,
 * before any request, with zero provider and zero unintended SIP sends.
 */
object VoipMsRecipientGuard {

    /** Preserve an explicit country through storage and retries. A bare number still needs line context. */
    internal fun providerPeer(address: String): String? {
        val digits = NanpNumber.digits(address) ?: return null
        val user = VoipMessageThreading.normalizeRemoteAddress(address).substringBefore('@')
        return if (explicitPlusOneNorthAmerica(user)) "+1$digits" else digits
    }

    /** Null: allowed. A fixed category: refuse before any request leaves. */
    fun refusal(recipient: String, lineDidNorthAmerican: Boolean = true): String? {
        val user = VoipMessageThreading.normalizeRemoteAddress(recipient).substringBefore('@')
        if (user.none { it.isDigit() }) return null
        val digits = NanpNumber.digits(recipient) ?: return bareForeignNational(user)
        if (explicitPlusOneNorthAmerica(user)) return null
        val area = digits.take(3)
        if (!areaAssignedNorthAmerica(area)) return VoipMsDirectPort.UNASSIGNED_AREA
        if (!lineDidNorthAmerican) return VoipMsDirectPort.NO_LINE_COUNTRY
        if (foreignOverlap(digits)) return VoipMsDirectPort.AMBIGUOUS_COUNTRY
        return null
    }

    /**
     * Recipients that are not rewritten "+1<digits>" keep their existing
     * refusals, except a bare national shape that is no North American number
     * at all (a foreign mobile such as 321 123 4567): it must not leave
     * through any sink either. An explicit international form keeps its route.
     */
    private fun bareForeignNational(user: String): String? {
        if (user.startsWith("+")) return null
        val digits = user.filter { it.isDigit() }
        if (digits.length == 10 && (digits[0] !in '2'..'9' || digits[3] !in '2'..'9')) {
            return VoipMsDirectPort.FOREIGN_NATIONAL_SHAPE
        }
        // A bare trunk prefix (0 or 8) before eleven digits is a foreign national form.
        if (digits.length == 11 && (digits[0] == '0' || digits[0] == '8')) {
            return VoipMsDirectPort.FOREIGN_NATIONAL_SHAPE
        }
        return null
    }

    /** "+1...", "(+1)...", "+ 1 ..." in the user part: unambiguous North American. */
    private fun explicitPlusOneNorthAmerica(user: String): Boolean =
        Regex("^\\s*\\(\\s*\\+\\s*1\\s*\\)|^\\s*\\+\\s*1(?=[\\s\\d])").containsMatchIn(user)

    /** The area code is assigned inside the North American or Caribbean numbering plan. */
    private fun areaAssignedNorthAmerica(area: String): Boolean {
        val attributed = CallerCountry.countryForInternationalDigits("1$area") ?: return false
        val supported = CountryGroup.NORTH_AMERICA.countries + CountryGroup.CARIBBEAN.countries
        return attributed in supported
    }

    /**
     * The same digit string is a foreign national form too: the area code is
     * North American but the string also belongs to a country outside the plan
     * (US-area vs foreign mobile prefix overlap). Attribution is read-only from
     * CallerCountry: the foreign country must own cc+digits.
     */
    private fun foreignOverlap(digits: String): Boolean {
        for ((area, iso) in OVERLAP_AREA_COUNTRY) {
            if (digits.take(3) != area) continue
            val cc = CallerCountry.callingCode(iso) ?: continue
            if (cc == "1") continue
            if (CallerCountry.countryForInternationalDigits(cc + digits) == iso) return true
        }
        val plan = CountryGroup.NORTH_AMERICA.countries + CountryGroup.CARIBBEAN.countries
        for (iso in CallerCountry.all) {
            if (iso in plan) continue
            val cc = CallerCountry.callingCode(iso) ?: continue
            if (cc == "1" || cc.length > 3) continue
            val international = cc + digits
            if (CallerCountry.countryForInternationalDigits(international) != iso) continue
            if (iso in CallerCountry.VALIDATED_COUNTRIES &&
                iso !in GENERAL_ONLY_COUNTRIES &&
                CallerCountry.isValidForCountry(international, iso)
            ) return true
        }
        return false
    }

    /** Countries whose pattern is generalDesc only: shape alone never proves a national form. */
    private val GENERAL_ONLY_COUNTRIES = setOf("GB", "IE", "DE", "FR", "HU", "IT", "ES", "AU")

    /** The issue's overlap cases: a North American area code that is also a foreign mobile trunk. */
    private val OVERLAP_AREA_COUNTRY = mapOf("912" to "RU", "917" to "PH")
}
