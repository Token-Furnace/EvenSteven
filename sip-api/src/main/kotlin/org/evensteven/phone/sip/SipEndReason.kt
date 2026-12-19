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
            val phrase = if (match != null) raw.substring(match.range.last + 1).trim() else ""
            val server = EMBEDDED_SERVER.find(raw)
                ?.groupValues?.get(1)?.trim()?.ifBlank { null }
            return SipEndReason(code = code, phrase = phrase, server = server, raw = raw)
        }
    }
}
