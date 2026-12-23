package org.evensteven.phone.eventlog

/**
 * Bounds and sanitizes peer-controlled / app-originated text before it is
 * stored - the same treatment as `SipDiagnostics.sanitize` in :app
 * (newline -> space, trim, truncate), applied at this boundary so no row can
 * ever hold an unbounded string or a raw multi-line blob.
 */
object EventLogSanitizer {
    fun sanitizePhrase(raw: String?): String? = sanitize(raw, EventLogLimits.REASON_PHRASE_MAX_CHARS)

    fun sanitizeDetail(raw: String?): String? = sanitize(raw, EventLogLimits.DETAIL_MAX_CHARS)

    private fun sanitize(raw: String?, maxChars: Int): String? {
        if (raw == null) return null
        val cleaned = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
            .take(maxChars)
        return cleaned.ifBlank { null }
    }
}
