package org.evensteven.phone.sip

/**
 * Issue #532: structured view of an engine's terminal "reason" text.
 *
 * Both engines report the reason as free text through
 * [VoipEngineListener.onCallEnded]:
 * - the linphone adapter builds `"SIP <code> <phrase>"` from liblinphone's
 *   `Call.errorInfo` on End/Error (and, before this issue, fell back to a
 *   generic message on a bare `Released`, losing the code);
 * - the baresip adapter forwards the pinned shim's dialog-close text
 *   verbatim, documented as e.g. `"486 ..."`, `"487 ..."` or a plain
 *   description.
 *
 * The coordinator must not depend on one engine's formatting, so this is
 * the single engine-neutral extraction point. It is pure Kotlin
 * (no Android types) and total: any input yields a value.
 *
 * Availability is honest per field:
 * - [code]/[phrase] are present only when the engine's text carries them.
 *   A baresip build whose shim reports plain text yields null.
 * - [server] is filled only when the text itself embeds
 *   `Server: <value>`; neither engine exposes the SIP `Server` header
 *   through its current host-side API, so it is normally null.
 */
data class SipEndReason(
    val code: Int?,
    val phrase: String,
    val server: String?,
    val raw: String,
) {
    /** A final SIP response (3xx-6xx), i.e. the request was rejected/completed remotely. */
    val isFinalResponse: Boolean
        get() = code != null && code in 300..699

    /** Busy-class final response; the Telecom busy presentation already covers it. */
    val isBusy: Boolean
        get() = code == 486 || code == 600

    /** Media negotiation refusal: the class behind the #532 video defect. */
    val isMediaRejection: Boolean
        get() = code == 488 || code == 415 || code == 606

    /** Short display form: `"488 Not Acceptable Here"`, the phrase alone, or the raw text. */
    val display: String
        get() = when {
            code != null && phrase.isNotBlank() -> "$code $phrase"
            code != null -> code.toString()
            phrase.isNotBlank() -> phrase
            else -> raw
        }

    companion object {
        // Anchored so ordinary text containing a number ("error 488 happened",
        // "4860 seconds") is never mistaken for a response code. "SIP " is the
        // Linphone prefix; baresip's shim text starts with the bare code.
        private val CODE_PREFIX =
            Regex("""^(?:SIP\s+)?([1-6]\d{2})(?:\s+|$)""", RegexOption.IGNORE_CASE)

        private val EMBEDDED_SERVER =
            Regex("""\bServer:\s*([^()\[\];]+)""", RegexOption.IGNORE_CASE)

        fun parse(text: String): SipEndReason {
            val raw = text.trim()
            val match = CODE_PREFIX.find(raw)
            val code = match?.groupValues?.get(1)?.toIntOrNull()
            // A line break inside the matched code separator means the status
            // line ended right after the code: the next line is not a phrase
            // (RFC 3261 §7.2), so it must never become the main line.
            val sameLine = match != null &&
                raw.substring(match.range.first, match.range.last + 1).none { it == '\r' || it == '\n' }
            val phrase = if (match != null && sameLine) {
                reasonPhrase(raw.substring(match.range.last + 1))
            } else {
                ""
            }
            val server = EMBEDDED_SERVER.find(raw)
                ?.groupValues?.get(1)?.trim()?.ifBlank { null }
            return SipEndReason(code = code, phrase = phrase, server = server, raw = raw)
        }

        /**
         * #833: the reason-phrase of the status line only. RFC 3261 §7.2:
         * `status-line = SIP-Version SP Status-Code SP Reason-Phrase CRLF` -
         * the phrase ends at the line end, so a header a shim appended on a
         * later line is never part of it. An embedded `Server:` value is
         * dropped here (it must never be displayed, #595 R4/#833); when that
         * cut happens, separator punctuation left dangling is trimmed. With
         * no Server value the phrase is returned exactly as received - no
         * trimming, no case change, no code-to-phrase substitution.
         */
        private fun reasonPhrase(rest: String): String {
            val firstLine = rest.lineSequence().firstOrNull().orEmpty()
            val header = EMBEDDED_SERVER_HEADER.find(firstLine) ?: return firstLine
            return firstLine.substring(0, header.range.first)
                .trimEnd { it.isWhitespace() || it in "([{;:,-" }
        }

        private val EMBEDDED_SERVER_HEADER =
            Regex("""\bServer\s*:""", RegexOption.IGNORE_CASE)
    }
}

/**
 * #833: an embedded RFC 3326 `Reason` header, as some engines/shim close
 * texts carry it instead of a bare `"<code> <phrase>"` prefix (linphone's
 * ErrorInfo exposes none; the baresip shim text may embed one).
 *
 * Reused verbatim from the svc-e slice's sip-api change (branch
 * fix/833-svc-e): do not fork it here or there; merge order decides who
 * lands it first and the rebase drops the duplicate.
 *
 * Honest per field: [protocol] is kept exactly as the header spells it
 * (unknown protocols are never rewritten), [cause] is the numeric
 * `cause=` parameter or null when absent/unparseable, [text] is the quoted
 * `text="..."` payload or null when absent. Multiple `Reason` lines resolve
 * to the first one.
 */
data class ReasonHeader(
    val protocol: String,
    val cause: Int?,
    val text: String?,
)

/** First embedded `Reason:` header line of [raw], or null when absent. */
fun parseReasonHeader(raw: String): ReasonHeader? {
    val line = REASON_LINE.find(raw) ?: return null
    val rest = line.groupValues[1].trim()
    if (rest.isBlank()) return null
    val semi = rest.indexOf(';')
    val protocol = (if (semi < 0) rest else rest.substring(0, semi)).trim()
    if (protocol.isBlank()) return null
    val params = if (semi < 0) "" else rest.substring(semi + 1)
    var cause: Int? = null
    var text: String? = null
    for (param in splitParams(params)) {
        val eq = param.indexOf('=')
        if (eq < 0) continue
        val name = param.substring(0, eq).trim().lowercase()
        val value = param.substring(eq + 1).trim()
        when (name) {
            "cause" -> cause = value.toIntOrNull()
            "text" -> text = unquote(value)
        }
    }
    return ReasonHeader(protocol = protocol, cause = cause, text = text)
}

// RFC 3326 §2: Reason = "Reason" HCOLON reason-value *(COMMA reason-value)
private val REASON_LINE = Regex("(?m)^\\s*Reason\\s*:(.*)$")

/** Split header parameters on `;` without breaking quoted strings. */
private fun splitParams(params: String): List<String> {
    val out = mutableListOf<String>()
    var depth = false
    var start = 0
    for (i in params.indices) {
        val c = params[i]
        if (c == '"' && (i == 0 || params[i - 1] != '\\')) depth = !depth
        if (c == ';' && !depth) {
            out.add(params.substring(start, i))
            start = i + 1
        }
    }
    out.add(params.substring(start))
    return out
}

/** Strip one pair of surrounding double quotes; otherwise keep honest. */
private fun unquote(value: String): String {
    val t = value.trim()
    return if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) t.substring(1, t.length - 1) else t
}
