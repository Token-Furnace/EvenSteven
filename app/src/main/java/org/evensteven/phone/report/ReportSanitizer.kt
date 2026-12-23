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

    // Hyphens, minus signs, dots, brackets and spaces as Asian keyboards type them
    // too, and the invisible direction marks around numbers in Arabic or Hebrew text.
    private const val PHONE_SEPARATOR =
        "[\\s().\\-/\\u00A0\\u00AD\\u2010-\\u2015\\u2212\\u3000\\u30FC\\uFF08\\uFF09\\uFF0D\\uFF0E\\uFF0F" +
            "\\u200B-\\u200F\\u202A-\\u202F\\u2060-\\u2069]"

    private const val PASSWORD_WORD =
        "(?:password|passwd|pwd|passcode|passphrase|token|secret|(?:api|auth|access|private)[ _-]?key|" +
            "passwort|kennwort|contraseña|пароль|salasana|parool|parole|slaptažodis|" +
            "密码|密碼|パスワード|סיסמה|كلمة المرور|كلمة السر|رمز عبور|گذرواژه)"

    private const val ACCOUNT_WORD =
        "(?:ext(?:ension)?s?|accounts?|user ?names?|users?|logins?)"

    private val patterns: List<Regex> = listOf(
        // Addresses first: their parts would otherwise match the later rules.
        Regex("(?i)\\b(?:sips?|tel|smsto|sms|mmsto|mms|im|xmpp|mailto):\\S+"),
        Regex("(?i)\\b(?:[a-z][a-z0-9+.-]*://|www\\.)\\S+"),
        // user@host, also with a host that has no dot, an IP address or a port.
        Regex("[^\\s@<>\"'(),;]+@[^\\s@<>\"'(),;]+"),
        // "password: x", "password is x", and "password x1" when x1 has a digit.
        Regex(
            "(?i)(?<!\\p{L})$PASSWORD_WORD[\"']?" +
                "(?:\\s*[:=\\uFF1A]\\s*|\\s+(?:is|ist|es)\\s+|\\s+(?=\\S*\\p{Nd}))\\S+"
        ),
        Regex("(?i)(?<!\\p{L})$ACCOUNT_WORD\\s*[:=\\uFF1A]\\s*\\S+"),
        Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b"),
        // IPv6: a "::" form, or at least four groups (a clock time has three).
        // A colon may stand right before or after it, as in "server:2001:db8::1:".
        Regex("(?i)(?<!\\w)\\[?(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?(?:%\\w+)?]?(?!\\w)"),
        Regex("(?i)(?<!\\w)\\[?[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){3,}(?:%\\w+)?]?(?!\\w)"),
        // Host names such as pbx.example.com, in any script.
        Regex("(?i)(?<![\\p{L}\\p{Nd}])(?:[\\p{L}\\p{Nd}](?:[\\p{L}\\p{Nd}-]*[\\p{L}\\p{Nd}])?\\.)+\\p{L}{2,}(?::\\d+)?"),
        // Seven or more digits of any script, with usual phone separators.
        Regex("[+(\\uFF0B\\uFF08]*\\p{Nd}(?:$PHONE_SEPARATOR{0,4}\\p{Nd}){6,}"),
        // Short internal numbers, when named as such.
        Regex(
            "(?i)(?<!\\p{L})$ACCOUNT_WORD(?!\\p{L})\\.?(?:\\s*(?:number|no\\.?|is|#))*\\s*\\p{Nd}{2,}" +
                "(?:\\s*(?:,|&|and|or)\\s*\\p{Nd}{2,})*"
        ),
    )

    fun sanitizeFreeText(input: String): SanitizedText {
        val clean = patterns.fold(input) { text, pattern -> pattern.replace(text) { REMOVED } }
        return SanitizedText(text = clean.trim(), warned = clean != input)
    }
}
