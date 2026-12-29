package org.evensteven.phone.model

/**
 * Provider/server-controlled words the app may show, bounded and screened in
 * exactly one place (#1235 review finding 1). The SIP reason-text bound
 * (p1080/#757) builds on the same helper: ONE helper, no duplicate.
 */
object ProviderWords {

    /**
     * One line, bounded: provider text is network- or user-supplied free text,
     * so neither length nor line breaks are taken from it. RFC 3261 §7.2
     * reason phrases end at CRLF; a shim may still append headers or control
     * characters, so every control character (C0/C1 including NEL), line or
     * paragraph separator and bidi override collapses to a space. The bound
     * counts code points, so truncation can never leave a lone surrogate in
     * the text handed to Telecom/the UI.
     */
    fun bound(text: String): String {
        val clean = UNSAFE_DISPLAY_CHARS.replace(text, " ").trim()
        if (clean.codePointCount(0, clean.length) <= MAX_REASON_TEXT) return clean
        return clean.substring(0, clean.offsetByCodePoints(0, MAX_REASON_TEXT))
    }

    /**
     * Credential/header-shaped provider text: an Authorization header value or
     * a `password=<value>` / `password: <value>` assignment must never be
     * shown. Benign wording such as "Wrong password" or "Authorization
     * required" (no colon after the word) is the provider's own wording and
     * stays verbatim.
     */
    fun secretShaped(text: String?): Boolean =
        text != null && (text.contains("authorization:", ignoreCase = true) ||
            SECRET_ASSIGNMENT.containsMatchIn(text))

    private const val MAX_REASON_TEXT = 120

    private val UNSAFE_DISPLAY_CHARS =
        Regex("""[\u0000-\u001F\u007F-\u009F\u2028\u2029\u202A-\u202E\u2066-\u2069]""")

    private val SECRET_ASSIGNMENT = Regex("password\\s*[:=]", RegexOption.IGNORE_CASE)
}
