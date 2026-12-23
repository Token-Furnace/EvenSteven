package org.evensteven.phone.report

data class SanitizedText(
    val text: String,
    /** True when something was removed, so the screen can say so. */
    val warned: Boolean,
)

/**
 * Issue #828: removes private details from what the user typed. Crash details
 * do not pass through here; [StackLines] never picks up private text.
 *
 * Removing too much is fine (the user sees the result and can reword it),
 * removing too little is not. Names of people cannot be recognised reliably, so
 * the screen asks the user to check for them.
 */
object ReportSanitizer {

    const val REMOVED = "[removed]"

    private val patterns: List<Regex> = listOf(
        // Addresses first: their parts would otherwise match the later rules.
        Regex("(?i)\\b(?:sips?|tel|smsto|sms|mmsto|mms|im|xmpp|mailto):\\S+"),
        Regex("(?i)\\b(?:[a-z][a-z0-9+.-]*://|www\\.)\\S+"),
        // user@host, also with a host that has no dot, an IP address or a port.
        Regex("[^\\s@<>\"'(),;]+@[^\\s@<>\"'(),;]+"),
        Regex(
            "(?i)\\b(?:password|passwd|pwd|passphrase|token|secret|api[_-]?key|auth[_-]?key|access[_-]?key|private[_-]?key)\\b" +
                "[\"']?(?:\\s*[:=]\\s*|\\s+is\\s+)\\S+"
        ),
        Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b"),
        // IPv6: a "::" form, or at least four groups (a clock time has three).
        Regex("(?i)(?<![\\w:])\\[?(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){0,6})?(?:%\\w+)?]?(?![\\w:])"),
        Regex("(?i)(?<![\\w:])\\[?[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){3,7}(?:%\\w+)?]?(?![\\w:])"),
        // Host names such as pbx.example.com.
        Regex("(?i)\\b(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}\\b(?::\\d+)?"),
        // Seven or more digits of any script, with usual phone separators.
        Regex("[+(]*\\p{Nd}(?:[\\s().\\-\\u2010-\\u2015\\u00A0/]{0,3}\\p{Nd}){6,}"),
        // Short internal numbers, when named as such.
        Regex("(?i)\\b(?:ext|extension|account|username|user|login)\\b\\.?\\s*[:=#]?\\s*\\p{Nd}{2,}"),
    )

    fun sanitizeFreeText(input: String): SanitizedText {
        val clean = patterns.fold(input) { text, pattern -> pattern.replace(text) { REMOVED } }
        return SanitizedText(text = clean.trim(), warned = clean != input)
    }
}
