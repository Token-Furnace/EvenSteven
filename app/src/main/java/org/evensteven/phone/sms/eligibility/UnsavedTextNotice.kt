package org.evensteven.phone.sms.eligibility

/**
 * Pure chunking for the "only in this notice" storage-failure notice: a long
 * unsaved text (many parts) must not be cut off by one notification. The
 * Android glue posts one notice per chunk; the chunks join back to the exact
 * body, in order. No Android types, so a plain JVM unit test reaches this.
 */
internal object UnsavedTextNotice {

    /** Well under platform big-text truncation ranges. */
    const val MAX_CHUNK_CHARS = 2000

    /** Split [body] into <=[MAX_CHUNK_CHARS] pieces whose join is [body]. */
    fun chunks(body: String): List<String> {
        if (body.length <= MAX_CHUNK_CHARS) return listOf(body)
        val out = mutableListOf<String>()
        var start = 0
        while (start < body.length) {
            var end = minOf(start + MAX_CHUNK_CHARS, body.length)
            // Do not split a surrogate pair (emoji) across two notices.
            if (end < body.length && body[end - 1].isHighSurrogate()) end--
            out += body.substring(start, end)
            start = end
        }
        return out
    }

    /**
     * Full text of notice [index] of [total]: the header sentence, an
     * explicit part marker when there are several, then that chunk.
     */
    fun noticeText(header: String, chunk: String, index: Int, total: Int): String =
        if (total <= 1) {
            header + "\n" + chunk
        } else {
            header + "\n(part " + (index + 1) + "/" + total + ")\n" + chunk
        }
}
