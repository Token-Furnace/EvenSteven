package org.evensteven.remotecontrol

/**
 * Redaction boundary for the EvenSteven live-call event stream (issue #489,
 * #624 HOLD rework).
 *
 * Everything that reaches an [EvenStevenEvent.Text] or a free-text event field
 * passes through here first. The rules are deliberately lossy - the stream
 * must never become a second copy of personal content:
 *
 *  - phone/number-like digit spans with 4+ digits (including international and
 *    separator-grouped forms such as `+1 (555) 123-4567`) are masked to
 *    `***` + the last two digits;
 *  - `user@domain` becomes `***@***` (neither user nor domain survives);
 *  - credential-shaped fragments (`password=...`, `Bearer ...`, `Basic ...`,
 *    `api_key: ...`) and long opaque tokens are replaced with `***`;
 *  - account/line labels are emitted ONLY when they start with `Lab`
 *    (case-insensitive); anything else falls back to the non-personal line
 *    KIND (`sip`/`sim`/`cellular`);
 *  - DTMF presses carry the literal key [EvenStevenEvent.Press.DTMF_KEY], never
 *    the digit;
 *  - text is bounded to [DEFAULT_MAX_TEXT_LENGTH] characters.
 *
 * Pure JVM, no state, unit-testable without a device.
 */
object EvenStevenEventSanitizer {

    const val DEFAULT_MAX_TEXT_LENGTH: Int = 160

    /** Non-personal line kinds allowed to stand in for a suppressed label. */
    private val LINE_KINDS = setOf("sip", "sim", "cellular", "line")

    private const val MASK: String = "***"

    /**
     * A maximal number-ish span: starts and ends with a digit, with `+`,
     * spaces, parentheses, dashes, dots and slashes allowed inside. The
     * separator set is intentionally broad so grouped/international forms are
     * masked as one span instead of leaking their inner groups.
     */
    private val NUMBER_SPAN = Regex("[+]?\\d[\\d ()\\-./\\u2013]*\\d")

    private val EMAIL = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+")

    private val CREDENTIAL = Regex(
        "(?i)\\b(password|passwd|pwd|token|secret|api[_\\- ]?key|apikey|authorization|auth)" +
            "(\\s*[:=]\\s*)(?!bearer(?=\\s+\\S)|basic(?=\\s+\\S))(\\S+)"
    )

    private val BEARER = Regex(
        "(?i)\\bbearer\\b[,:;.()\\[\\]{}<>\"'_-]*" +
            "(?:\\s+[,:;.()\\[\\]{}<>\"'_-]*(?:bearer|basic)\\b)*" +
            "[\\s,:;.()\\[\\]{}<>\"'_-]*[A-Za-z0-9._~+/\\-=]+=*"
    )

    /** `Basic <base64-ish token>` credentials (case-insensitive scheme word). */
    private val BASIC = Regex(
        "(?i)\\bbasic\\b[,:;.()\\[\\]{}<>\"'_-]*" +
            "(?:\\s+[,:;.()\\[\\]{}<>\"'_-]*(?:bearer|basic)\\b)*" +
            "[\\s,:;.()\\[\\]{}<>\"'_-]*[A-Za-z0-9+/=\\-_.~]+=*"
    )

    /** Long opaque token-ish run (base64/hex/jwt-ish); long enough to be a credential, not prose. */
    private val LONG_TOKEN = Regex("[A-Za-z0-9+/=_-]{16,}")

    /** Masks every digit span of 4+ digits to `***` + last two digits. */
    fun maskNumbers(value: String): String = NUMBER_SPAN.replace(value) { match ->
        val digits = match.value.filter { it.isDigit() }
        if (digits.length >= 4) MASK + digits.takeLast(2) else match.value
    }

    /** Replaces every `user@domain` with `***@***`. */
    fun maskEmails(value: String): String = EMAIL.replace(value, "$MASK@$MASK")

    /**
     * Full free-text redaction: e-mail addresses first (so neither half of an
     * address survives), then `Bearer ...` / `Basic ...` scheme tokens, other
     * credential-shaped fragments, long opaque tokens, number spans; then
     * truncation. A credential value that is exactly a scheme word
     * (`bearer`/`basic`) is left to the scheme rules instead of being eaten.
     */
    fun sanitizeText(value: String, maxLength: Int = DEFAULT_MAX_TEXT_LENGTH): String {
        var out = value.trim()
        out = maskEmails(out)
        out = BEARER.replace(out, "Bearer $MASK")
        out = BASIC.replace(out, "Basic $MASK")
        out = CREDENTIAL.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + MASK }
        out = LONG_TOKEN.replace(out, MASK)
        out = maskNumbers(out)
        return if (out.length > maxLength) out.take(maxLength) + "…" else out
    }

    /**
     * Account/line label policy: emit the label only when it starts with
     * `Lab` (case-insensitive, already masked like any other text); otherwise
     * emit only the non-personal line kind. [kind] is coerced to the allowed
     * set so arbitrary personal text can never masquerade as a kind.
     */
    fun sanitizeLineLabel(raw: String?, kind: String): String {
        val safeKind = kind.lowercase().takeIf { it in LINE_KINDS } ?: "line"
        val value = raw?.trim().orEmpty()
        return if (value.startsWith("Lab", ignoreCase = true)) sanitizeText(value) else safeKind
    }

    /** Stable catalog tag check: tags are lowercase ids; anything else is redacted. */
    fun sanitizeTag(tag: String): String =
        tag.takeIf { TAG.matches(it) } ?: "unknown"

    /**
     * Call-key policy for the caption event stream (#834): the key is an
     * opaque engine token, bounded and charset-limited. Anything that is not
     * a plain token (whitespace, quotes, control characters, absurd length)
     * is replaced by `unknown` rather than partially kept.
     */
    fun sanitizeCallId(raw: String): String {
        val value = raw.trim()
        return value.takeIf { CALL_ID.matches(it) } ?: "unknown"
    }

    /**
     * Log-sink form of [event] (#834): the in-memory ring keeps caption text
     * verbatim for the authenticated transport, but a logcat line must never
     * become a second copy of personal content. Caption TEXT IS DROPPED
     * ENTIRELY from the logged form - the sanitizer masks PII patterns but
     * keeps ordinary prose (independent audit finding, 2026-12-22), so a
     * pattern-masked transcript is still a transcript in logcat. The call key
     * is bounded to a token and reasons collapse to category tokens. Every
     * other event type is already sanitized at construction and returned
     * unchanged.
     */
    fun redactForLog(event: EvenStevenEvent): EvenStevenEvent = when (event) {
        is EvenStevenEvent.Caption -> event.copy(
            call = sanitizeCallId(event.call),
            text = null,
            // Reasons are code-defined category tokens; anything else (raw
            // backend text, paths) collapses instead of being logged.
            reason = event.reason?.let { raw ->
                raw.lowercase().takeIf { REASON_TOKEN.matches(it) } ?: "other"
            },
        )
        else -> event
    }

    private val TAG = Regex("[a-z][a-z0-9_]{0,63}")

    /** Opaque call key: bounded token, no whitespace/quotes/control characters. */
    private val CALL_ID = Regex("[A-Za-z0-9._:@+-]{1,64}")

    /** Category token for logged reasons: lowercase word, never free text. */
    private val REASON_TOKEN = Regex("[a-z0-9_]{1,48}")
}
