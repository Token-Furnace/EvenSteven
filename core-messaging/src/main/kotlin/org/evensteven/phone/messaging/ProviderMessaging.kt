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

    /** False: this source only receives, so the line sends as if it had no provider source. */
    val canSend: Boolean get() = true

    /**
     * Sources that number their messages differently must not read each other's
     * cursor, so each kind has its own saved one. "" is the relay's.
     */
    val cursorScope: String get() = ""

    /** Set by a source that reads a mailbox: its cursor belongs to that mailbox only, see [MailboxPlace]. */
    val mailbox: MailboxIdentity? get() = null
}

/**
 * voip.ms gives one message the same id at every source: the relay passes it
 * on bare, the mailbox with [MAILBOX_PREFIX]. A line that changes its source
 * reads the last messages again there and must know them by either name.
 */
object ProviderMessageIds {
    const val MAILBOX_PREFIX = "mailbox:"

    fun atOtherSource(providerId: String): String =
        if (providerId.startsWith(MAILBOX_PREFIX)) providerId.removePrefix(MAILBOX_PREFIX) else MAILBOX_PREFIX + providerId
}

data class ProviderMediaRef(val ref: String, val contentType: String)

data class ProviderMedia(val contentType: String, val bytes: ByteArray)

data class ProviderIncoming(
    val providerId: String,
    val peer: String,
    val timestampMs: Long,
    val text: String,
    val media: List<ProviderMediaRef>,
    /** A text arrived but can never be read; [text] is empty and the user must be told. */
    val unreadable: Boolean = false,
    /** A short text that may also arrive by SIP MESSAGE, see [SmsCopies]. */
    val maybeAlsoBySip: Boolean = false,
)

enum class ProviderStatus { PENDING, ACCEPTED, DELIVERED, REFUSED, UNKNOWN }

/** Status change of a message this app sent, named by its own reference. [reason]: the carrier's words when it did not arrive, or empty. */
data class ProviderStatusChange(val clientRef: String, val status: ProviderStatus, val reason: String = "")

sealed class ProviderFetch {
    data class Page(
        val incoming: List<ProviderIncoming>,
        val statuses: List<ProviderStatusChange>,
        val cursor: String,
        val more: Boolean = false,
        /** Something for another phone number was passed over: the line's own number may be set wrong. */
        val otherNumber: Boolean = false,
    ) : ProviderFetch()

    /** [reason] is a fixed category, never message content or an address. */
    data class Unavailable(val reason: String) : ProviderFetch()
}

data class ProviderOutgoing(
    val clientRef: String,
    val peer: String,
    val text: String,
    val media: List<ProviderMedia>,
    /** The person asked for another try of a message shown as failed; never set on an automatic repeat. */
    val retry: Boolean = false,
)

sealed class ProviderSendOutcome {
    /**
     * The provider answered; only [ProviderStatus.ACCEPTED] may be shown as sent.
     * [reason] is empty, a fixed category or the carrier's short words, never
     * message content, an address, a token or a number.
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

    /** True when [text] fits one SMS (160 GSM-7 septets, or 70 UTF-16 units). */
    fun fitsOneSms(text: String): Boolean = SmsLength.count(text).parts <= 1

    /**
     * Short texts keep using SIP. Only texts that need more than one SMS, and
     * pictures, use the provider, and only to a phone number: an extension or
     * another SIP user is never sent through the provider.
     *
     * Compatibility shim for existing callers: [providerReady] only said a
     * provider port exists for the line, not which kind it is. False delegates
     * as neither token nor relay; true delegates as token and relay, whose
     * relay branch reproduces the old routing, so old results are unchanged.
     */
    fun choose(remoteAddress: String, text: String, mediaSizes: List<Int>, providerReady: Boolean): Way =
        chooseFor(remoteAddress, text, mediaSizes, line = LineMessaging(token = providerReady, relay = providerReady))

    // Open product decision: the default route for long text on a token-only line.
    val DEFAULT_LONG_TEXT: LongTextRoute = LongTextRoute.SIP_SPLIT

    enum class LongTextRoute {
        SIP_SPLIT,
        TOKEN_ONE_MESSAGE
    }

    fun chooseFor(
        remoteAddress: String,
        text: String,
        mediaSizes: List<Int>,
        line: LineMessaging,
        longText: LongTextRoute = DEFAULT_LONG_TEXT
    ): Way = when {
        NanpNumber.digits(remoteAddress) == null || (!line.token && !line.relay) ->
            if (mediaSizes.isEmpty()) Way.SIP else Way.TOO_LARGE

        mediaSizes.isNotEmpty() -> when {
            mediaSizes.size > MAX_MEDIA -> Way.TOO_LARGE
            mediaSizes.sum() > MAX_MEDIA_BYTES -> Way.TOO_LARGE
            SmsLength.utf8Bytes(text) > MAX_TEXT -> Way.TOO_LARGE
            else -> Way.PROVIDER
        }

        mediaSizes.isEmpty() && line.relay -> when {
            fitsOneSms(text) -> Way.SIP
            SmsLength.utf8Bytes(text) > MAX_TEXT -> Way.TOO_LARGE
            else -> Way.PROVIDER
        }

        mediaSizes.isEmpty() && line.token -> when {
            SmsLength.utf8Bytes(text) <= SmsLength.TOKEN_SMS_BYTES && fitsOneSms(text) -> Way.SIP
            longText == LongTextRoute.TOKEN_ONE_MESSAGE -> when {
                SmsLength.utf8Bytes(text) > MAX_TEXT -> Way.TOO_LARGE
                else -> Way.PROVIDER
            }
            else -> Way.SIP
        }

        else -> if (mediaSizes.isEmpty()) Way.SIP else Way.TOO_LARGE
    }
}

/** North American numbers, the only ones MMS reaches at voip.ms. */
object NanpNumber {
    /** The ten digits of [address] ("+1 226-…", "1226…@host", "sip:226…"), or null when it is something else. */
    fun digits(address: String): String? {
        val user = VoipMessageThreading.normalizeRemoteAddress(address).substringBefore('@')
        if (user.any { !it.isDigit() && it !in "+-(). " }) return null
        val digits = user.filter(Char::isDigit)
        // Safety (#1361): a peer written with an explicit country code must be
        // North American (country code 1), never another country whose digits
        // merely match the NANP shape — rewriting it to +1 would send the text
        // to an unrelated North American number. Refuse instead.
        if ('+' in user) {
            val eleven = if (digits.length == 11 && digits[0] == '1') digits else null
            val ten = eleven?.drop(1)
            return ten?.takeIf { it.length == 10 && it[0] in '2'..'9' && it[3] in '2'..'9' }
        }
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
