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

    // IP/date shapes are classified from their digit groups rather than one
    // exact regex: the spellings are too varied (2-digit years, leading-zero
    // and misaligned parts, 2-part years, 2-10 dotted groups, NBSP/paren
    // separators). Group lengths are counted in code points and digit runs use
    // \p{Nd}, so JVM and Android classify the same text the same way; \s is
    // ASCII-only by default on the JVM and Android's regex support can differ,
    // which is the platform divergence to avoid.
    private val NUMBER_GROUP_RUN = Regex("\\p{Nd}+")

    private data class NumberShape(
        val groups: List<String>,
        val hasDot: Boolean,
        val digitCount: Int,
    )

    private fun numberShape(value: String): NumberShape {
        val groups = NUMBER_GROUP_RUN.findAll(value).map { it.value }.toList()
        return NumberShape(
            groups = groups,
            hasDot = value.contains('.'),
            digitCount = groups.sumOf { it.codePointCount(0, it.length) },
        )
    }

    private fun digitValue(group: String): Int =
        buildString {
            group.codePoints().forEach { append(Character.getNumericValue(it)) }
        }.toIntOrNull() ?: -1

    /**
     * True when a PHONE_LIKE value is date/IP-shaped rather than a phone.
     * Removing too much is fine (the user sees the result and can reword);
     * leaving an IP/date fragment visible is not. The tests pin both the
     * removals and the valid-phone controls.
     */
    private fun isDateOrIpShape(shape: NumberShape): Boolean {
        val lengths = shape.groups.map { it.codePointCount(0, it.length) }
        val values = shape.groups.map(::digitValue)

        // Three-part dates: the middle part is a 1-2 digit month/day, so
        // dd-mm-yy, yy-mm-dd, yyyy-mm-dd, dd-mm-yyyy, leading-zero/misaligned
        // parts and yy-first all fall here. The middle-length guard keeps
        // 3-group international numbers such as "00 555 0100" (middle 3 digits)
        // on the phone path.
        if (shape.groups.size == 3 &&
            lengths[1] in 1..2 && lengths[2] in 2..4 && lengths[0] in 1..4
        ) return true
        // mm-yyyy-dd / dd-yyyy-mm spellings.
        if (shape.groups.size == 3 &&
            lengths[1] == 4 && lengths[0] in 1..2 && lengths[2] in 1..2
        ) return true
        // Two-part year-month / month-year / yy-mm.
        if (shape.groups.size == 2) {
            val first = lengths[0]
            val second = lengths[1]
            if ((first == 4 && second in 1..2) ||
                (first in 1..2 && second == 4) ||
                (first in 1..2 && second in 1..2)
            ) return true
        }

        if (shape.hasDot) {
            val allShort = lengths.all { it in 1..3 }
            // 2-3 dotted groups of 1-3 digit octets: catches 192.168,
            // 192.168.100 and 172.16.0. A leading 555 or a 456 octet is not
            // a valid IPv4, so "555.123.456" and "123.456.789" stay on the
            // phone path.
            if (shape.groups.size in 2..3 && allShort && values.all { it in 0..255 }) return true
            // 4 groups of 1-3 digits regardless of octet values: catches
            // 256.256.256.256 and 999.168.0.1 (and over-removes exotic
            // 4-group dotted phones, which the doc allows).
            if (shape.groups.size == 4 && allShort) return true
            // 4 groups, first three valid octets, last octet out of range:
            // 192.168.0.1000 is an invalid IPv4, not a phone.
            if (shape.groups.size == 4 &&
                lengths.take(3).all { it <= 3 } &&
                values.take(3).all { it in 0..255 } &&
                values[3] !in 0..255
            ) return true
            // 5+ dotted groups of 1-3 digits: dotted fragments/floods.
            if (shape.groups.size >= 5 && allShort) return true
            // E.164 numbers are at most 15 digits; a dotted 16+ digit value
            // cannot be a phone.
            if (shape.digitCount >= 16) return true
        }
        return false
    }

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

    private const val CONTACT_FUNCTION_WORD =
        "(?i:the|a|an|my|our|your|his|her|their|other|another|someone|nobody|them|him|me|us|it|" +
            "back|again|from|to|at|on|in|with|after|before|when|while|and|but|or|for|twice|once|" +
            "voicemail|number|line|phone|side)"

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
            "Calls stopped during a call|Last crash or freeze)\\s*\\n\\s{0,3}(?:=+|-{3,})\\s*\\n[^\\n]*\\n?"),
        rule("(?ms)^\\s{0,3}>\\s{0,3}#{1,6}\\s*(?:Description|Steps to Reproduce|Expected Behavior|Environment|" +
            "Calls stopped during a call|Last crash or freeze)[^\\n]*\\n(?:>[^\\n]*\\n?)*"),
        rule("#\\d{1,7}(?!\\d)"),
        rule("(?<!\\S)@[A-Za-z0-9_]{2,}"),
        rule("</?[a-zA-Z][^>]*>"),
        rule("\\|"),
        // Automation / instruction text addressed to a model or a reader.
        rule("(?i)\\b(?:ignore|disregard|forget)\\s+(?:all\\s+)?(?:previous\\s+)?instructions\\b[\\s\\S]{0,200}"),
        rule("(?i)\\b(?:you are|act as|system :)\\b[\\s\\S]{0,200}"),
        // Lowercase names after prepositions stay for the review screen to catch.
        Regex(
            "(?i:(?<![0-9A-Za-z_])(?:called|calling|dialed|dialled|contact(?:ed)?|reached)\\s+(?:the\\s+)?)" +
                "(?:\\p{Lu}[\\p{L}\\p{Mn}]+(?:\\s+\\p{Lu}[\\p{L}\\p{Mn}]+){1,3}" +
                "|(?!(?:$CONTACT_FUNCTION_WORD)\\b)\\p{Ll}+(?:\\p{Mn}*)\\s+" +
                "(?!(?:$CONTACT_FUNCTION_WORD)\\b)\\p{Ll}+(?:\\p{Mn}*))" +
                "|(?i:(?<![0-9A-Za-z_])(?:from|to|at|regarding|about|with)\\s+(?:the\\s+)?)" +
                "\\p{Lu}[\\p{L}\\p{Mn}]+(?:\\s+\\p{Lu}[\\p{L}\\p{Mn}]+){1,3}"
        ),
    )

    /**
     * The stopped-call number field. Only a phone-shaped value (digits and the
     * usual separators, an optional leading +) is a number: it is masked with
     * the last three digits kept (#851). SIP URIs, e-mails, names, short stubs,
     * IP addresses and dates are not phone numbers and are removed, including
     * non-canonical spellings: spaces/NBSP/parens/hyphens between octets or
     * date parts, fullwidth/Arabic-Indic digits, 2-digit years, leading-zero
     * and misaligned date parts, 2-part years, and dotted IP fragments with
     * 2-10 groups or out-of-range octets. The shape check runs before the
     * phone allowlist so none of these can fall through to
     * Masking.maskNumber with removed=false.
     */
    fun sanitizeNumber(value: String): NumberSanitized {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return NumberSanitized(text = "", removed = false)
        if (isDateOrIpShape(numberShape(trimmed))) return NumberSanitized(REMOVED, true)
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
