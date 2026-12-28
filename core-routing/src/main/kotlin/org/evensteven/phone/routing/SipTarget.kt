package org.evensteven.phone.routing

/**
 * Canonicalizes user dialpad input into a SIP / SIPS request URI.
 *
 * Examples (local domain "biloxi.com"):
 *  - "alice@acme.com"      -> sip:alice@acme.com
 *  - "doug"                -> sip:doug@biloxi.com
 *  - "sip:alice@acme.com"  -> sip:alice@acme.com
 *  - "sips:alice@acme.com" -> sips:alice@acme.com
 *  - "200"                 -> sip:200@biloxi.com
 *  - "+1 (555) 123-4567"   -> sip:+15551234567@biloxi.com
 *
 * Pure JVM: no Android dependencies, fully unit-testable. The same rules are used by
 * CallRouter (authoritative), DialpadSheet (preview) and LinphoneEngine (defense-in-depth).
 */
object SipTarget {

    enum class InvalidReason {
        EMPTY,
        MISSING_USER,
        MISSING_DOMAIN,
        MISSING_LOCAL_DOMAIN,
        ILLEGAL_CHARACTER
    }

    sealed interface Result {
        data class Resolved(
            val uri: String,
            val user: String,
            val domain: String,
            val expandedLocalDomain: Boolean
        ) : Result

        data class Invalid(val reason: InvalidReason) : Result
    }

    private const val SCHEME_SIP = "sip"
    private const val SCHEME_SIPS = "sips"
    private const val SCHEME_TEL = "tel"

    // Characters accepted in a named (non-numeric) SIP user part. Unicode letters/digits are
    // accepted so international names work; these are the RFC 3261 user-unreserved marks plus
    // percent-encoding. '#' and '?' are deliberately excluded because they delimit fragments /
    // URI headers and would silently change the request target.
    private const val USER_EXTRA = "-._~!$&'()*+,;=/=%"

    // Characters that make up a legacy keypad dial string (feature codes included).
    private const val NUMERIC_DIAL_CHARS = "0123456789+*#,;"

    /**
     * Returns true when the input is clearly intended as a SIP target: explicit sip/sips
     * scheme, an '@', or letters (but not a tel: URI, whose "tel" prefix is not a name).
     */
    fun looksLikeSipTarget(input: String): Boolean {
        val text = stripAndNormalize(input)
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        if (lower.startsWith("$SCHEME_SIPS:")) return true
        if (lower.startsWith("$SCHEME_SIP:")) return true
        if (lower.startsWith("$SCHEME_TEL:")) return false
        return text.contains('@') || text.any { it.isLetter() }
    }

    fun resolve(rawInput: String, localDomain: String): Result {
        var text = stripAndNormalize(rawInput)
        if (text.isEmpty()) return Result.Invalid(InvalidReason.EMPTY)

        // Accept a pasted contact entry such as: "Alice" <sip:alice@acme.com>
        extractAngleBracketedUri(text)?.let { text = stripAndNormalize(it) }
        if (text.isEmpty()) return Result.Invalid(InvalidReason.EMPTY)

        var scheme: String? = null
        when {
            text.startsWith("$SCHEME_SIPS:", ignoreCase = true) -> {
                scheme = SCHEME_SIPS
                text = text.substring(SCHEME_SIPS.length + 1)
            }
            text.startsWith("$SCHEME_SIP:", ignoreCase = true) -> {
                scheme = SCHEME_SIP
                text = text.substring(SCHEME_SIP.length + 1)
            }
            text.startsWith("$SCHEME_TEL:", ignoreCase = true) -> {
                scheme = SCHEME_TEL
                text = text.substring(SCHEME_TEL.length + 1)
            }
        }
        text = text.trim()
        if (text.isEmpty()) return Result.Invalid(InvalidReason.EMPTY)

        val domain = localDomain.trim()

        // Legacy numeric / feature-code dial strings, e.g. 200, +1 (555) 123-4567, *101#.
        // tel: URIs are numeric-only by definition.
        val numeric = toNumericTarget(text)
        if (numeric != null) {
            if (domain.isEmpty()) return Result.Invalid(InvalidReason.MISSING_LOCAL_DOMAIN)
            if (!isValidDomain(domain)) return Result.Invalid(InvalidReason.ILLEGAL_CHARACTER)
            val effectiveScheme = if (scheme == SCHEME_SIPS) SCHEME_SIPS else SCHEME_SIP
            return Result.Resolved(
                uri = "$effectiveScheme:$numeric@$domain",
                user = numeric,
                domain = domain,
                expandedLocalDomain = true
            )
        }
        if (scheme == SCHEME_TEL) {
            // A tel: URI that is not numeric is malformed.
            return Result.Invalid(InvalidReason.ILLEGAL_CHARACTER)
        }

        val at = text.lastIndexOf('@')
        val user: String
        val targetDomain: String
        val expanded: Boolean
        if (at >= 0) {
            user = text.substring(0, at).trim()
            targetDomain = text.substring(at + 1).trim()
            if (user.isEmpty()) return Result.Invalid(InvalidReason.MISSING_USER)
            if (targetDomain.isEmpty()) return Result.Invalid(InvalidReason.MISSING_DOMAIN)
            expanded = false
        } else {
            user = text.trim()
            if (user.isEmpty()) return Result.Invalid(InvalidReason.MISSING_USER)
            if (domain.isEmpty()) return Result.Invalid(InvalidReason.MISSING_LOCAL_DOMAIN)
            targetDomain = domain
            expanded = true
        }

        // Canonical numeric URIs (e.g. sip:200@domain or sip:*101#@domain) stay valid and
        // idempotent even though '#' is not legal in a named user part.
        val userIsValid = isNumericDialUser(user) || isValidNamedUser(user)
        if (!userIsValid) return Result.Invalid(InvalidReason.ILLEGAL_CHARACTER)
        if (!isValidDomain(targetDomain)) return Result.Invalid(InvalidReason.ILLEGAL_CHARACTER)

        return Result.Resolved(
            uri = "${scheme ?: SCHEME_SIP}:$user@$targetDomain",
            user = user,
            domain = targetDomain,
            expandedLocalDomain = expanded
        )
    }

    private fun stripAndNormalize(input: String): String =
        CallRouter.stripInvisibleBidi(CallRouter.normalizeUnicodeDigits(input)).trim()

    private fun extractAngleBracketedUri(text: String): String? {
        val open = text.lastIndexOf('<')
        val close = text.lastIndexOf('>')
        if (open < 0 || close <= open) return null
        val inside = text.substring(open + 1, close).trim()
        val lower = inside.lowercase()
        return when {
            lower.startsWith("$SCHEME_SIP:") ||
                lower.startsWith("$SCHEME_SIPS:") ||
                lower.startsWith("$SCHEME_TEL:") -> inside
            else -> null
        }
    }

    /**
     * Returns the legacy numeric dial string (digits, '+', '*', '#', ',', ';') when the whole
     * input is numeric apart from benign phone formatting, or null when it is not numeric.
     */
    private fun toNumericTarget(text: String): String? {
        var hasDialChar = false
        val out = StringBuilder(text.length)
        // Skip the domestic trunk zero written as "(0)" right after a leading country code:
        // "+44 (0) 7400..." -> "+447400...". Only a complete "(0)" trunk immediately after
        // "+<country-code digits>" is dropped. A significant zero such as Italian "+39 (02)"
        // is preserved, and a "(0)" trunk without a country code (misplaced trunk) is rejected.
        var skipTrunk = 0
        for (i in text.indices) {
            if (skipTrunk > 0) {
                skipTrunk--
                continue
            }
            val ch = text[i]
            val s = out.toString()
            val trunkContext = s.contains('+') && s.substringAfter('+').all { it in '0'..'9' }
            when {
                ch in '0'..'9' -> {
                    out.append(ch)
                    hasDialChar = true
                }
                ch == '+' || ch == '*' || ch == '#' || ch == ',' || ch == ';' -> {
                    out.append(ch)
                    if (ch == '*' || ch == '#') hasDialChar = true
                }
                ch == '-' || ch == '.' || ch.isWhitespace() -> Unit
                ch == '(' -> {
                    // Trunk zero: '+<cc> (0)' -> drop the whole "(0)".
                    if (trunkContext && i + 2 <= text.lastIndex &&
                        text[i + 1] == '0' && text[i + 2] == ')') {
                        skipTrunk = 2 // skip the '0' and ')'
                        continue // drop '('
                    }
                    // A "(0)" trunk without a country code is misplaced: reject it.
                    if (!trunkContext && i + 2 <= text.lastIndex &&
                        text[i + 1] == '0' && text[i + 2] == ')') {
                        return null
                    }
                    continue // skip '(' as formatting
                }
                ch == ')' -> continue // skip ')' as formatting
                else -> return null
            }
        }
        return if (hasDialChar && out.isNotEmpty()) out.toString() else null
    }

    private fun isNumericDialUser(user: String): Boolean =
        user.isNotEmpty() && user.all { it in NUMERIC_DIAL_CHARS }

    private fun isValidNamedUser(user: String): Boolean {
        if (user.isEmpty()) return false
        // A named user must contain at least one letter/digit; punctuation-only strings are
        // almost always typos, not addresses.
        if (user.none { it.isLetterOrDigit() }) return false
        if (!hasValidPercentEncoding(user)) return false
        return user.all { ch ->
            ch.isLetterOrDigit() || ch in USER_EXTRA
        }
    }

    /**
     * Percent escapes must be well-formed and must not decode to control characters
     * (e.g. %0d%0a), which could otherwise smuggle SIP header separators.
     */
    private fun hasValidPercentEncoding(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            if (value[i] == '%') {
                if (i + 2 >= value.length) return false
                val hex = value.substring(i + 1, i + 3)
                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
                val code = hex.toInt(16)
                if (code < 0x20 || code == 0x7F) return false
                i += 3
            } else {
                i++
            }
        }
        return true
    }

    private fun isValidPort(port: String): Boolean =
        port.all { it in '0'..'9' } && port.toIntOrNull()?.let { it <= 65535 } == true

    private fun isValidDomain(domain: String): Boolean {
        if (domain.isEmpty()) return false
        // Reject whitespace and characters that would inject URI structure/headers.
        if (domain.any { ch ->
                ch.isWhitespace() ||
                    ch.isISOControl() ||
                    ch in "<>\"\\@{},"
            }
        ) {
            return false
        }

        val hostPart = domain.substringBefore(';')
        if (hostPart.isEmpty()) return false

        if (hostPart.startsWith("[")) {
            // IPv6 literal, optionally followed by :port
            val close = hostPart.indexOf(']')
            if (close < 0) return false
            val inside = hostPart.substring(1, close)
            if (inside.isEmpty()) return false
            if (!inside.all { it.isDigit() || it in "abcdefABCDEF:." }) return false
            val rest = hostPart.substring(close + 1)
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return false
                val port = rest.substring(1)
                if (!isValidPort(port)) return false
            }
        } else {
            val host = hostPart.substringBefore(':')
            if (host.isEmpty()) return false
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) {
                return false
            }
            if (host.contains(':')) return false
            if (hostPart.contains(':')) {
                val port = hostPart.substringAfter(':')
                if (!isValidPort(port)) return false
            }
        }

        // URI parameters such as ;transport=tcp or ;user=phone
        if (';' in domain) {
            val params = domain.substringAfter(';')
            if (params.isEmpty()) return false
            if (!params.all { it.isLetterOrDigit() || it in "._-=;" }) return false
        }
        return true
    }
}
