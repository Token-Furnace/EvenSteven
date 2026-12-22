package org.evensteven.phone.eventlog

/**
 * Masking for the #851 export (privacy ruling: numbers and names are masked by
 * default; codes, timestamps and kinds stay verbatim; phrase TEXT stays
 * verbatim too, but number spans embedded in any free text - detail or reason
 * phrase - are masked like numbers everywhere else).
 *
 * These are deliberately conservative and lossless to test: the LAST 3 digits
 * of any number stay visible so a user can still recognize their own line,
 * everything before them becomes `*`.
 */
object Masking {
    /**
     * Masks all but the last 3 digits, preserving non-digit characters in
     * place (`+`, spaces, dashes, parentheses). Fewer than 4 digits are
     * returned unchanged: there is nothing meaningful left to hide.
     */
    fun maskNumber(raw: String): String {
        val digits = raw.count { it.isDigit() }
        if (digits < 4) return raw
        var seen = 0
        return buildString(raw.length) {
            for (c in raw) {
                if (!c.isDigit()) {
                    append(c)
                } else {
                    append(if (digits - seen <= 3) c else '*')
                    seen++
                }
            }
        }
    }

    /** Masks each whitespace-separated word to its initial plus `*`s. */
    fun maskName(raw: String): String =
        raw.split(Regex("\\s+"))
            .joinToString(" ") { word ->
                when {
                    word.isEmpty() -> word
                    word.length == 1 -> word
                    else -> word.first() + "*".repeat(word.length - 1)
                }
            }

    /**
     * Masks numbers inside free text (e.g. `detail`), so a phone number hidden
     * in a detail string cannot bypass the export mask.
     *
     * Deliberately over-masks: a span of digits and phone separators
     * (`+ ( ) - . space`) with 7+ digits is treated as one number and masked as
     * a whole (last 3 digits visible), then any remaining 4+ digit run is
     * masked too. A date or an id in free text may be masked as well - that is
     * the safe direction for an export.
     */
    fun maskText(raw: String): String {
        val spanned = PHONE_SPAN.replace(raw) { match ->
            if (match.value.count { it.isDigit() } >= 7) maskNumber(match.value) else match.value
        }
        return DIGIT_RUN.replace(spanned) { match -> maskNumber(match.value) }
    }

    // \p{Nd} = any Unicode decimal digit (fullwidth, Arabic-Indic, ...), so a
    // number cannot bypass the mask by using non-ASCII digits; Char.isDigit in
    // maskNumber uses the same Unicode property.
    private val PHONE_SPAN = Regex("""[\p{Nd}+(][\p{Nd}\s().+-]*\p{Nd}""")
    private val DIGIT_RUN = Regex("""\p{Nd}{4,}""")
}

/**
 * Plain-text export of stored rows (masked by default).
 *
 * Core only in this slice: it produces the file-ready [String]; no UI, share
 * sheet or FileProvider wiring exists yet (that belongs to the consumers
 * slice, together with the #846 call card).
 */
object EventLogExport {
    /**
     * One stable `key=value` line per event, oldest first. Null fields are
     * omitted; free strings are quoted and escaped.
     */
    fun export(rows: List<EventLogRow>, masked: Boolean = true): String = buildString {
        appendLine(if (masked) HEADER else HEADER_UNMASKED)
        for (row in rows) appendLine(formatEvent(row, masked))
    }

    fun formatEvent(row: EventLogRow, masked: Boolean = true): String = buildString {
        append("id=").append(row.id)
        append(" ts_wall_ms=").append(row.tsWallMs)
        append(" ts_elapsed_ms=").append(row.tsElapsedMs)
        append(" kind=").append(row.kind)
        row.direction?.let { append(" direction=").append(it) }
        row.lineRef?.let { append(" line_ref=").append(quote(maskIf(masked, it))) }
        row.callId?.let { append(" call_id=").append(quote(maskIf(masked, it))) }
        row.outcome?.let { append(" outcome=").append(it) }
        row.sipCode?.let { append(" sip_code=").append(it) }
        // The reason phrase is server-supplied free text: it can echo a dialed
        // number or a URI ("480 Temporarily Unavailable for +1 555 123-4567"),
        // so it goes through the same mask as detail in masked mode. Codes
        // (sip_code, q850_cause) stay verbatim: they are enumerations, not text.
        row.sipReasonPhrase?.let { append(" sip_reason_phrase=").append(quote(maskIf(masked, it))) }
        row.q850Cause?.let { append(" q850_cause=").append(it) }
        row.androidDisconnectCode?.let { append(" android_disconnect_code=").append(it) }
        row.detail?.let { append(" detail=").append(quote(maskIf(masked, it))) }
    }

    const val HEADER = "# EvenSteven event log export (masked; numbers keep last 3 digits)"

    /**
     * Unmasked export header. It must say so plainly: an unmasked file holds
     * full phone numbers and names, and a reader (or a support agent) must
     * never mistake it for the redacted one.
     */
    const val HEADER_UNMASKED = "# EvenSteven event log export (UNMASKED; contains full phone numbers and names)"

    private fun maskIf(masked: Boolean, value: String): String =
        if (masked) Masking.maskText(value) else value

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
