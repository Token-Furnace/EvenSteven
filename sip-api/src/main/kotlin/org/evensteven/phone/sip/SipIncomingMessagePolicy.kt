package org.evensteven.phone.sip

/**
 * What an incoming SIP MESSAGE is, for the engines (issue #1114; the
 * empty-piece half of long-text loss in docs/TEXTING-MATRIX.md row 6).
 *
 * No silent texting failures: a message that was meant for the user but
 * carries no readable text (only a picture or a file, or one empty piece
 * of a long text sent as separate SIP MESSAGEs) must still reach the
 * conversation as a visible placeholder row instead of being dropped.
 * Protocol chatter that is never meant for the user (typing notices,
 * delivery reports) stays invisible.
 *
 * Pure and engine-neutral: engines feed it the text they could read plus
 * the content type(s) they saw, never the content itself.
 */
object SipIncomingMessagePolicy {

    enum class Kind {
        /** Readable text (or text with attachments): show it as sent. */
        TEXT,

        /**
         * Meant for the user but nothing readable: store one row with an
         * empty body; the conversation renders a "cannot show" notice for
         * it, so the arrival (and any gap in a multi-piece text) is seen.
         */
        UNSUPPORTED_PLACEHOLDER,

        /** Typing notice or delivery report: never shown, never stored. */
        NOT_FOR_USER,
    }

    /** Content types that are protocol chatter, never user text (RFC 5485, RFC 5366 IMDN). */
    private val NOT_FOR_USER_MARKERS = listOf("im-iscomposing", "delivery-status", "imdn")

    fun classify(body: String, contentType: String?, contentTypes: List<String> = emptyList()): Kind {
        if (body.isNotBlank()) return Kind.TEXT
        val seen = listOfNotNull(contentType) + contentTypes
        // A blank typing notice or delivery report stays invisible; a blank
        // message of any other kind (image, file, empty text piece) does not.
        return if (seen.any { type -> NOT_FOR_USER_MARKERS.any { it in type.lowercase() } }) {
            Kind.NOT_FOR_USER
        } else {
            Kind.UNSUPPORTED_PLACEHOLDER
        }
    }

    /**
     * One log line about a text-less arrival: content type and size only,
     * never content. [sizes] are the byte sizes of the parts seen.
     */
    fun describe(contentType: String?, contentTypes: List<String>, sizes: List<Int>): String {
        val types = listOfNotNull(contentType) + contentTypes
        val shown = types.joinToString(",").ifBlank { "unknown" }
        return "contentType=$shown parts=${sizes.size} bytes=${sizes.sum()}"
    }
}
