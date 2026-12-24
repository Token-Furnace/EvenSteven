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

    /**
     * Types the engine asks its SIP library to take in a MESSAGE (RFC 3428
     * section 7: a UA answers 415 to a body type it does not accept, so an
     * unlisted type never reaches the app and the user sees nothing). The
     * library matches exactly, with no wildcard, so the common ones are named.
     * All of them become the "cannot show" row; nothing is opened or fetched.
     * The multipart types cover a body the library does not split into parts
     * (RFC 5621 section 4.2).
     */
    val ACCEPTED_CONTENT_TYPES: List<String> = listOf(
        "image/png", "image/jpeg", "image/jpg", "image/pjpeg", "image/gif", "image/webp", "image/bmp",
        "image/heic", "image/heif", "image/avif", "image/tiff", "image/svg+xml",
        "video/mp4", "video/3gpp", "video/3gpp2", "video/quicktime", "video/webm", "video/mpeg",
        "audio/mpeg", "audio/mp4", "audio/aac", "audio/amr", "audio/amr-wb", "audio/3gpp", "audio/ogg",
        "audio/wav", "audio/x-wav", "audio/webm",
        "application/pdf", "application/octet-stream", "application/zip", "application/json", "application/xml",
        "application/msword", "application/rtf", "application/smil", "application/vcard+xml",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "text/html", "text/vcard", "text/x-vcard", "text/directory", "text/x-vcalendar", "text/xml",
        "text/markdown", "text/rtf", "message/cpim",
        "multipart/mixed", "multipart/related", "multipart/alternative",
        // Acrobits / Groundwire file transfer (a link; never fetched).
        "application/x-acro-filetransfer+json",
    )

    /** Content types that are protocol chatter, never user text (RFC 3994 isComposing, RFC 5438 IMDN). */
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
     * Starts the message id of a placeholder that stands for something other
     * than text (a picture, a file). The id is kept in the stored row, so such
     * a row is not later taken for a lost piece of a long text (#1145).
     */
    const val NON_TEXT_ID_PREFIX = "non-text:"

    /** True when any body or part is neither text nor a container of parts. */
    fun isNonText(contentType: String?, contentTypes: List<String> = emptyList()): Boolean =
        (listOfNotNull(contentType) + contentTypes).map { it.lowercase() }.any {
            "/" in it && it != "/" && !it.startsWith("text/") && !it.startsWith("multipart/")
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
