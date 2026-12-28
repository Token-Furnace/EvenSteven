package org.evensteven.phone.messaging

/**
 * One line that has both the voip.ms 3CX direct sending token and a message
 * relay (issue #738, D2). A composite [ProviderMessagePort] over the two:
 * the direct token can only send, the relay can also receive, so receiving,
 * statuses and wake come from the relay, while a send goes direct only when
 * the direct address can serve that exact message.
 *
 * This port exists only when the line has a relay ([EvenStevenApp] builds it
 * only for a configured, usable relay on an enabled account), so delegating
 * [fetch], [media] and [wakeAt] to the relay unconditionally is safe: the
 * direct address has no fetch side at all ([ProviderFetch.Unavailable] with
 * "direct_no_fetch", no media, no wake), and returning that for a dual-config
 * line would silently kill receiving and delivery statuses, which arrive
 * only via [fetch].
 *
 * Sends are routed, never pre-refused here: a message the direct address
 * cannot serve goes to the relay unchanged (a long text without pictures
 * included — the direct limit without pictures is 160 characters). A message
 * the direct address can serve goes to direct, and its outcome is reported
 * unchanged, including a provider REFUSED: once a request has left for
 * voip.ms, falling back to the relay could send the same text twice.
 *
 * [retriesNoAnswer] is false, fail-closed. The direct address has no
 * reference field, so a direct-routed [ProviderSendOutcome.NoAnswer] may
 * have left and must never be retried with the same clientRef. The contract
 * ([ProviderMessagePort.retriesNoAnswer]) is a single val with no message
 * argument, so this composite cannot promise per-route retry safety to the
 * caller: it cannot say "retry only the relay-routed ones". The safe global
 * answer is therefore never-retry — a NoAnswer marks the message unknown
 * ("may have been sent") and only a user resend may send it again. The relay
 * dedupes by clientRef, so relay-routed sends would be retry-safe on their
 * own; losing that safety here is the accepted fail-closed tradeoff.
 *
 * No token or number is ever logged or printed: [toString] is a constant and
 * delegates' own toString values are never interpolated.
 */
class VoipMsDualPort(
    private val config: VoipMsDirectConfig,
    private val direct: VoipMsDirectPort,
    private val relay: RelayMessagePort,
) : ProviderMessagePort {

    override fun fetch(cursor: String): ProviderFetch = relay.fetch(cursor)

    override fun media(ref: String): ByteArray? = relay.media(ref)

    override fun wakeAt(endpoint: String): Boolean = relay.wakeAt(endpoint)

    override fun send(message: ProviderOutgoing): ProviderSendOutcome {
        // #1457: an ambiguous recipient must not reach either sink, and a
        // refused recipient must never fall back to the relay.
        VoipMsRecipientGuard.refusal(message.peer, lineDidNorthAmerican = config.sendFrom != null)
            ?.let { return ProviderSendOutcome.Answered(ProviderStatus.REFUSED, it) }
        return if (directCanServe(message)) direct.send(message) else relay.send(message)
    }

    // Fail-closed: see the class KDoc. A direct-routed NoAnswer may have
    // left, and the contract val cannot promise per-route retry safety.
    override val retriesNoAnswer: Boolean get() = false

    /** Never prints the token or any number. */
    override fun toString(): String = "VoipMsDualPort"

    /**
     * True exactly when [VoipMsDirectPort] would let this request leave:
     * mirrors VoipMsDirectPort.refuseLocally's conditions one for one. False:
     * nothing is refused locally here, the send goes to the relay instead.
     */
    private fun directCanServe(message: ProviderOutgoing): Boolean {
        if (!config.isUsable) return false
        if (NanpNumber.digits(message.peer) == null) return false
        val limit = if (message.media.isEmpty()) TEXT_WITHOUT_PICTURE else ProviderSendPolicy.MAX_TEXT
        if (message.text.length > limit) return false
        if (message.media.size > ProviderSendPolicy.MAX_MEDIA) return false
        if (message.media.any { it.bytes.size > MAX_MEDIA_BYTES_PER_FILE }) return false
        if (message.media.sumOf { it.bytes.size.toLong() } > ProviderSendPolicy.MAX_MEDIA_BYTES) return false
        if (message.media.any { mediaMime(it.contentType) == null }) return false
        return true
    }

    companion object {
        private const val TEXT_WITHOUT_PICTURE = 160
        private const val MAX_MEDIA_BYTES_PER_FILE = 1_300_000

        /** voip.ms takes JPG, GIF, PNG, MP3, WAV, MIDI, MP4, 3GP only; null: not sendable. Mirrors VoipMsDirectPort. */
        private fun mediaMime(contentType: String): String? {
            val t = contentType.trim().lowercase()
            if (t.isEmpty()) return null
            if ('/' in t) return ALLOWED_MIME[t] // a declared mime must be one voip.ms reads, spellings canonicalised
            return BARE_MIME[t]
        }

        // Mirrors VoipMsDirectPort's mime tables; keep in step with it.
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
