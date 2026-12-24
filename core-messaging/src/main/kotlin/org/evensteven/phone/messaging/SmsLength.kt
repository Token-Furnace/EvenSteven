package org.evensteven.phone.messaging

/**
 * The single place that counts a text in various units.
 *
 * All functions here are pure and depend on no Android SDK.
 */
object SmsLength {
    // ── token API limits (voip.ms) ──────────────────────────────────
    const val TOKEN_SMS_BYTES = 160
    const val TOKEN_LONG_BYTES = 2048

    /**
     * The voip.ms direct port refuses a text over this many characters when
     * it carries no picture. The port compares `String.length`, so an emoji
     * counts as two and the unit is characters, not bytes (#949).
     */
    const val TOKEN_TEXT_CHARS = 160

    // ── on-air SMS limits (3GPP TS 23.040) ─────────────────────────
    const val SINGLE_GSM7 = 160
    const val PART_GSM7 = 153
    const val SINGLE_UCS2 = 70
    const val PART_UCS2 = 67

    /**
     * UTF-8 byte length of [text].
     *
     * A lone surrogate counts as the 1 byte that [String.toByteArray] with
     * UTF-8 produces for it (its replacement byte).
     */
    fun utf8Bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /**
     * Count [text] in all relevant units.
     *
     * [Count.parts] follows the standard rules:
     * - a text that fits one SMS uses the single limit (160 septets / 70 units);
     * - a longer text is packed greedily into parts of 153 septets / 67 units,
     *   and a GSM-7 extension character or a surrogate pair that would straddle
     *   a part boundary is moved whole to the next part;
     * - empty text produces 0 parts.
     */
    data class Count(
        val chars: Int,
        val utf8Bytes: Int,
        val gsm7: Boolean,
        val units: Int,
        val parts: Int,
        val perPart: Int,
    )

    fun count(text: String): Count {
        val chars = text.codePoints().count().toInt()
        val utf8 = utf8Bytes(text)
        val gsm7 = text.all { it in GSM7 || it in GSM7_DOUBLE }

        return if (gsm7) countGsm7(text, chars, utf8) else countUcs2(text, chars, utf8)
    }

    private const val GSM7 =
        "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?" +
            "¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"

    private const val GSM7_DOUBLE = "^{}\\[~]|€\u000C"

    private fun countGsm7(text: String, chars: Int, utf8: Int): Count {
        val septets: Int = text.length + text.count { it in GSM7_DOUBLE }
        if (septets == 0) return Count(chars, utf8, true, 0, 0, SINGLE_GSM7)
        if (septets <= SINGLE_GSM7) return Count(chars, utf8, true, septets, 1, SINGLE_GSM7)
        var parts = 1
        var fill = 0
        for (ch in text) {
            val cost = if (ch in GSM7_DOUBLE) 2 else 1
            if (fill + cost > PART_GSM7) {
                parts += 1
                fill = 0
            }
            fill += cost
        }
        return Count(chars, utf8, true, septets, parts, PART_GSM7)
    }

    private fun countUcs2(text: String, chars: Int, utf8: Int): Count {
        val units = text.length
        if (units == 0) return Count(chars, utf8, false, 0, 0, SINGLE_UCS2)
        if (units <= SINGLE_UCS2) return Count(chars, utf8, false, units, 1, SINGLE_UCS2)
        var parts = 1
        var fill = 0
        var i = 0
        while (i < text.length) {
            val pair = text[i] in '\uD800'..'\uDBFF' &&
                i + 1 < text.length && text[i + 1] in '\uDC00'..'\uDFFF'
            val cost = if (pair) 2 else 1
            if (fill + cost > PART_UCS2) {
                parts += 1
                fill = 0
            }
            fill += cost
            i += cost
        }
        return Count(chars, utf8, false, units, parts, PART_UCS2)
    }

    // ── Composer hint (no strings, app module renders the labels) ───
    data class ComposerHint(
        val show: Boolean,
        val chars: Int,
        val bytes: Int,
        val parts: Int,
        val special: Boolean,
        val overLimit: Boolean,
        val limitBytes: Int?
    )

    fun composerHint(
        text: String,
        hasPicture: Boolean,
        line: LineMessaging?,
        way: ProviderSendPolicy.Way
    ): ComposerHint {
        val c = count(text)
        val cb = c.utf8Bytes
        // A token-only line without a picture is refused by the direct port
        // over [TOKEN_TEXT_CHARS] characters (String.length), whatever its
        // byte count or SMS part count, so this hint claims no byte limit
        // there and flags over-limit by characters (#949). In every other
        // provider case the byte limit applies: 2048 bytes when the request
        // carries media_urls (a picture, or a long token text: over 160
        // bytes or more than one SMS part), otherwise the 160-byte token
        // limit. A relay has the 2048-byte limit for every text.
        val tokenOnlyWithoutPicture = line?.token == true && !line.relay && !hasPicture
        val limitBytes = if (way == ProviderSendPolicy.Way.PROVIDER && line != null && (line.token || line.relay)) {
            if (tokenOnlyWithoutPicture) null
            else if (line.relay || hasPicture || cb > TOKEN_SMS_BYTES || c.parts > 1) TOKEN_LONG_BYTES
            else TOKEN_SMS_BYTES
        } else null

        val overLimit = way == ProviderSendPolicy.Way.TOO_LARGE ||
            (limitBytes != null && cb > limitBytes) ||
            (tokenOnlyWithoutPicture && way == ProviderSendPolicy.Way.PROVIDER &&
                text.length > TOKEN_TEXT_CHARS)
        val show = c.chars >= 120 || c.parts > 1 || overLimit

        return ComposerHint(
            show = show,
            chars = c.chars,
            bytes = cb,
            parts = c.parts,
            special = !c.gsm7,
            overLimit = overLimit,
            limitBytes = limitBytes
        )
    }
}

/** Description of a messaging line: token-only, relay-only, both, or neither. */
data class LineMessaging(
    val token: Boolean,
    val relay: Boolean
)
