package org.evensteven.phone.messaging

/**
 * Port for a provider's own message service (issue #42), next to SIP MESSAGE.
 *
 * Providers such as voip.ms turn long texts and pictures into MMS, and MMS
 * does not travel over SIP. This port carries those messages. It knows no SIP
 * engine, so every engine behaves the same, and no provider login: an
 * implementation holds at most a credential for ONE line.
 */
interface ProviderMessagePort {
    /** Messages and status changes after [cursor] ("" = from the beginning). */
    fun fetch(cursor: String): ProviderFetch

    /** Bytes of one attachment, or null when it cannot be had right now. */
    fun media(ref: String): ByteArray?

    /** Idempotent per [ProviderOutgoing.clientRef]: repeating it never sends a second message. */
    fun send(message: ProviderOutgoing): ProviderSendOutcome

    /** Asks the source to wake this phone at [endpoint] when something arrives; empty stops it. False: try again later, or not supported. */
    fun wakeAt(endpoint: String): Boolean = false

    /**
     * False: a NoAnswer must never be retried. Providers without a reference
     * field cannot tell a repeat apart, so the caller marks the message as
     * unknown ("may have been sent") instead of sending again with the same
     * reference. True (default): staying SENDING and repeating with the same
     * reference is safe, the source dedupes by [ProviderOutgoing.clientRef].
     */
    val retriesNoAnswer: Boolean get() = true
}

data class ProviderMediaRef(val ref: String, val contentType: String)

data class ProviderMedia(val contentType: String, val bytes: ByteArray)

data class ProviderIncoming(
    val providerId: String,
    val peer: String,
    val timestampMs: Long,
    val text: String,
    val media: List<ProviderMediaRef>,
)

enum class ProviderStatus { PENDING, ACCEPTED, DELIVERED, REFUSED, UNKNOWN }

/** Status change of a message this app sent, named by its own reference. */
data class ProviderStatusChange(val clientRef: String, val status: ProviderStatus)

sealed class ProviderFetch {
    data class Page(
        val incoming: List<ProviderIncoming>,
        val statuses: List<ProviderStatusChange>,
        val cursor: String,
        val more: Boolean = false,
    ) : ProviderFetch()

    /** [reason] is a fixed category, never message content or an address. */
    data class Unavailable(val reason: String) : ProviderFetch()
}

data class ProviderOutgoing(
    val clientRef: String,
    val peer: String,
    val text: String,
    val media: List<ProviderMedia>,
)

sealed class ProviderSendOutcome {
    /**
     * The provider answered; only [ProviderStatus.ACCEPTED] may be shown as sent.
     * [reason] is the provider's own words exactly as received (a status/code/reason
     * string, an HTTP error field, a SIP code+phrase): carried verbatim as the
     * message's errorDetail. Empty when the provider gave none; a fixed category
     * never message content, an address, a token or a number.
     */
    data class Answered(val status: ProviderStatus, val reason: String = "") : ProviderSendOutcome()

    /** No answer. The message may have left: repeat with the same reference only. */
    data object NoAnswer : ProviderSendOutcome()
}

/** Which way a message leaves a line that has a provider message service. */
object ProviderSendPolicy {
    const val MAX_TEXT = 2048
    const val MAX_MEDIA = 3

    /** Total picture bytes; voip.ms takes about 1.2 MB. */
    const val MAX_MEDIA_BYTES = 1_200_000

    enum class Way { SIP, PROVIDER, TOO_LARGE }

    private const val GSM7 =
        "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?" +
            "¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private const val GSM7_DOUBLE = "^{}\\[~]|€\u000C"

    /** True when [text] fits one SMS (160 GSM-7 septets, or 70 UTF-16 units). */
    fun fitsOneSms(text: String): Boolean {
        if (text.any { it !in GSM7 && it !in GSM7_DOUBLE }) return text.length <= 70
        val septets = text.length + text.count { it in GSM7_DOUBLE }
        return septets <= 160
    }

    /**
     * Short texts keep using SIP. Only texts that need more than one SMS, and
     * pictures, use the provider, and only to a phone number: an extension or
     * another SIP user is never sent through the provider.
     */
    fun choose(remoteAddress: String, text: String, mediaSizes: List<Int>, providerReady: Boolean): Way = when {
        !providerReady || NanpNumber.digits(remoteAddress) == null ->
            if (mediaSizes.isEmpty()) Way.SIP else Way.TOO_LARGE
        mediaSizes.isEmpty() && fitsOneSms(text) -> Way.SIP
        text.length > MAX_TEXT || mediaSizes.size > MAX_MEDIA || mediaSizes.sum() > MAX_MEDIA_BYTES -> Way.TOO_LARGE
        else -> Way.PROVIDER
    }
}

/** North American numbers, the only ones MMS reaches at voip.ms. */
object NanpNumber {
    /** The ten digits of [address] ("+1 226-…", "1226…@host", "sip:226…"), or null when it is something else. */
    fun digits(address: String): String? {
        val user = VoipMessageThreading.normalizeRemoteAddress(address).substringBefore('@')
        if (user.any { !it.isDigit() && it !in "+-(). " }) return null
        val digits = user.filter(Char::isDigit)
        val ten = if (digits.length == 11 && digits[0] == '1') digits.drop(1) else digits
        return ten.takeIf { it.length == 10 && it[0] in '2'..'9' && it[3] in '2'..'9' }
    }

    /**
     * One thread per contact: the address already used on this line for the
     * same number ("+1226…" or "226…"), else [address] unchanged.
     */
    fun sameContact(address: String, known: List<String>): String {
        val wanted = digits(address) ?: return address
        return known.firstOrNull { digits(it) == wanted } ?: address
    }
}
