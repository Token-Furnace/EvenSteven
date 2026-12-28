package org.evensteven.phone.report

import org.evensteven.phone.eventlog.Masking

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

    /** A number field value: a real phone number masked last-3, anything else removed. */
    data class NumberSanitized(val text: String, val removed: Boolean)

    private val PHONE_LIKE = Regex("^\\+?[\\p{Nd} \t\u00A0().\\-]+$")
    // IP/date skeletons: Unicode digits and separators (spaces, parens, hyphens,
    // dots), 4-6 dot-separated groups of 1-3 digits with at least one dot, or
    // yyyy-mm-dd / dd-mm-yyyy with 4-1-2 / 1-2-4 digits. Checked before the
    // phone allowlist so non-canonical spellings cannot fall through to the
    // masked-last-3 path with removed=false.
    private val IP_EDGES = "[+\\s()\\-.]*"
    private val IP_GROUP_SEPARATOR = "[.\\s()\\-]+"
    private val IPV4_SKELETON =
        Regex("^(?=.*\\.)${IP_EDGES}\\p{Nd}{1,3}(?:${IP_GROUP_SEPARATOR}\\p{Nd}{1,3}){3,5}${IP_EDGES}$")
    private val DATE_SEPARATOR = "[-.\\s\\p{Z}]+"
    private val DATE_EDGES = "[+\\s()\\-.]*"
    private val DATE_YYYY_FIRST =
        Regex("^${DATE_EDGES}\\p{Nd}{4}${DATE_SEPARATOR}\\p{Nd}{1,2}${DATE_SEPARATOR}\\p{Nd}{1,2}${DATE_EDGES}$")
    private val DATE_DDMMYYYY =
        Regex("^${DATE_EDGES}\\p{Nd}{1,2}${DATE_SEPARATOR}\\p{Nd}{1,2}${DATE_SEPARATOR}\\p{Nd}{4}${DATE_EDGES}$")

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

    // Not \b and \w: Android counts Chinese or Arabic letters as word characters,
    // desktop Java does not. Such text is often written right up against an address.
    private const val START = "(?<![0-9A-Za-z_])"
    private const val END = "(?![0-9A-Za-z_])"

    // Latin with accents, and Cyrillic.
    private const val HOST_LETTER = "[a-z0-9\\u00C0-\\u024F\\u0400-\\u052F]"

    private fun rule(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
    private fun rule(pattern: String, vararg options: RegexOption) =
        Regex(pattern, (listOf(RegexOption.IGNORE_CASE) + options.toList()).toSet())

    private val patterns: List<Regex> = listOf(
        // Markdown images and reference definitions carry their URL inside the
        // construct; remove the whole thing before the bare URL rule, which
        // would otherwise leave "![alt" or "[label]:" behind.
        Regex("!\\[[^\\]]*\\]\\([^)]*\\)"),
        Regex("\\[[^\\]]*\\]\\[[^\\]]*\\]"),
        Regex("^\\s{0,3}\\[[^\\]]+\\]:\\s*\\S+", RegexOption.MULTILINE),
        // Addresses first: their parts would otherwise match the later rules.
        rule("$START(?:sips?|tel|smsto|sms|mmsto|mms|im|xmpp|mailto):\\S+"),
        rule("$START(?:[a-z][a-z0-9+.\\-]*://|www\\.)\\S+"),
        // user@host, also with a host that has no dot, an IP address or a port.
        rule("[^\\s@<>\"'(),;]+@[^\\s@<>\"'(),;]+"),
        // "password: x", "password is x", and "password x1" when x1 has a digit.
        rule(
            "$START$PASSWORD_WORD[\"']?" +
                "(?:\\s*[:=\\uFF1A]\\s*|\\s+(?:is|ist|es)\\s+|\\s+(?=\\S*\\p{Nd}))\\S+"
        ),
        rule("$START$ACCOUNT_WORD\\s*[:=\\uFF1A]\\s*\\S+"),
        rule("$START(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]+)?$END"),
        // IPv6: a "::" form, or at least four groups (a clock time has three).
        // A colon may stand right before or after it, as in "server:2001:db8::1:".
        rule("$START\\[?(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?::(?:[0-9a-f]{1,4}(?::[0-9a-f]{1,4})*)?(?:%[0-9a-z_]+)?\\]?$END"),
        rule("$START\\[?[0-9a-f]{1,4}(?::[0-9a-f]{1,4}){3,}(?:%[0-9a-z_]+)?\\]?$END"),
        // Host names such as pbx.example.com or müller.example.
        rule("$START(?:$HOST_LETTER(?:-*$HOST_LETTER)*\\.)+[a-z]{2,}$END(?::[0-9]+)?"),
        // Host names in other scripts, only with a known ending: a full stop
        // without a space is ordinary punctuation in some languages.
        rule("[\\p{L}\\p{Nd}.\\-]+\\.(?:рф|укр|бел|қаз|中国|中國|香港|台灣|台湾|新加坡|ישראל|ایران|السعودية|امارات|مصر)(?::[0-9]+)?"),
        // Seven or more digits of any script, with usual phone separators.
        rule("[+(\\uFF0B\\uFF08]*\\p{Nd}(?:$PHONE_SEPARATOR{0,4}\\p{Nd}){6,}"),
        // Short numbers 2..6 digits when named as such ("number 1234", "code 1234",
        // "ext. 6109", "extension is 6109"). A bare 4..6 digit run is left
        // alone: "error 404" and a clock are ordinary.
        rule(
            "$START(?:number|no\\.?|code|ext(?:ension)?s?|account(?:s)?|user ?names?|users?|logins?|" +
                "pin|password|passcode|passphrase|id|key)" +
                "(?![a-z])\\.?(?:\\s*(?:number|no\\.?|is|#))?[\\s:=\\uFF1A.]*" +
                "(\\p{Nd}{2,6}(?:$PHONE_SEPARATOR{0,2}\\p{Nd}{2,6}){0,2})" +
                "(?:\\s*(?:,|&|and|or)\\s*\\p{Nd}{2,6})*" +
                "(?![\\p{Nd}])"
        ),
        // Account labels written without a separator: "account LabAccountZXQ-7",
        // "accounts LabAccountZXQ-7", "account is ...", "account label ...",
        // "login ...". The label is a token that starts with a letter and carries
        // a digit (LabAccountZXQ-7), so plain words and versions ("1.1.9") stay.
        rule(
            "$START$ACCOUNT_WORD(?:s|name)?(?![a-z])[\\s:=\\uFF1A]*(?:label|id|no\\.?|number|is|of)?" +
                "[\\s:=\\uFF1A]*\\p{L}[\\p{L}\\p{Nd}_.\\-]*\\p{Nd}[\\p{L}\\p{Nd}_.\\-]*$END"
        ),
        // A bare account label: at least two capitalised words before a separator
        // and a digit ("AbcDefGhi-7"), or capitalised words plus an internal
        // capital run ("LabAccountZXQ-7"). This keeps ordinary hyphenated words
        // and error codes ("Error-404", "call-back") intact. Deliberately
        // case-sensitive: the sanitizer's default IGNORE_CASE would erase the
        // capitalisation that tells a label from an ordinary word.
        Regex(
            "$START(?:(?:\\p{Lu}\\p{Ll}+){2,}|\\p{Lu}\\p{Ll}+(?:\\p{Lu}\\p{Ll}+)*\\p{Lu}{2,})" +
                "[_\\-]\\p{Nd}[\\p{L}\\p{Nd}_.\\-]*$END"
        ),
        // Markdown / mentions / HTML / automation: the issue is public, so no
        // structure or instruction text from the user survives into the body.
        // A heading from the report's own template drops with the line that
        // would be its body, so a reason cannot smuggle a section in.
        rule(
            "(?im)^\\s{0,3}#{1,6}\\s*(?:Description|Steps to Reproduce|Expected Behavior|Environment|" +
                "Calls stopped during a call|Last crash or freeze)[^\\n]*\\n[^\\n]*\\n?"
        ),
        rule("^\\s{0,3}(?:```+|~~~+).*?(?:```+|~~~+)", RegexOption.DOT_MATCHES_ALL),
        rule("^\\s{0,3}```[^\\n]*\\n[\\s\\S]*?\\n\\s{0,3}```"),
        rule("^\\s{0,3}(?:#{1,6}\\s+).*$", RegexOption.MULTILINE),
        rule("`[^`]*`"),
        rule("(?<!\\S)\\[[^\\]]*\\]\\([^)]*\\)"),
        rule("<!--[\\s\\S]*?-->"),
        rule("(?im)^\\s{0,3}(?:Description|Steps to Reproduce|Expected Behavior|Environment|" +
            "Calls stopped during a call|Last crash or freeze)\\s*\\n\\s{0,3}(?:=+{3,}|-{3,})\\s*\\n[^\\n]*\\n?"),
        rule("(?ms)^\\s{0,3}>\\s{0,3}#{1,6}\\s*(?:Description|Steps to Reproduce|Expected Behavior|Environment|" +
            "Calls stopped during a call|Last crash or freeze)[^\\n]*\\n(?:>[^\\n]*\\n?)*"),
        rule("#\\d{1,7}(?!\\d)"),
        rule("(?<!\\S)@[A-Za-z0-9_]{2,}"),
        rule("</?[a-zA-Z][^>]*>"),
        rule("\\|"),
        // Automation / instruction text addressed to a model or a reader.
        rule("(?i)\\b(?:ignore|disregard|forget)\\s+(?:all\\s+)?(?:previous\\s+)?instructions\\b[\\s\\S]{0,200}"),
        rule("(?i)\\b(?:you are|act as|system :)\\b[\\s\\S]{0,200}"),
        // Contact names: "called Alice Smith" / "to Bob Jones" etc. Two
        // capitalized words after a contact verb are treated as a name.
        rule(
            "(?i)(?<![0-9A-Za-z_])(?:called|calling|dialed|dialled|contact(?:ed)?|reached|" +
                "from|to|at|regarding|about|with)\\s+(?:the\\s+)?" +
                "[A-Z][\\p{L}\\p{Mn}]+(?:\\s+[A-Z][\\p{L}\\p{Mn}]+){1,3}"
        ),
    )

    /**
     * The stopped-call number field. Only a phone-shaped value (digits and the
     * usual separators, an optional leading +) is a number: it is masked with
     * the last three digits kept (#851). SIP URIs, e-mails, names, short stubs,
     * IP addresses and dates are not phone numbers and are removed, including
     * non-canonical spellings (spaces/parens/hyphens between octets or date
     * parts, fullwidth/Arabic-Indic digits, trailing separators). The IP/date
     * skeletons are checked before the phone allowlist so they cannot fall
     * through to Masking.maskNumber with removed=false.
     */
    fun sanitizeNumber(value: String): NumberSanitized {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return NumberSanitized(text = "", removed = false)
        if (IPV4_SKELETON.matches(trimmed) || DATE_YYYY_FIRST.matches(trimmed) ||
            DATE_DDMMYYYY.matches(trimmed)
        ) return NumberSanitized(REMOVED, true)
        if (!PHONE_LIKE.matches(trimmed)) return NumberSanitized(REMOVED, true)
        val digits = trimmed.count { it.isDigit() }
        if (digits < 4) return NumberSanitized(REMOVED, true)
        return NumberSanitized(Masking.maskNumber(trimmed), false)
    }

    fun sanitizeFreeText(input: String): SanitizedText {
        val clean = patterns.fold(input) { text, pattern -> pattern.replace(text) { REMOVED } }
        return SanitizedText(text = clean.trim(), warned = clean != input)
    }
}
