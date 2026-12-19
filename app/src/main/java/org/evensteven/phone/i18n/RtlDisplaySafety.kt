package org.evensteven.phone.i18n

import org.evensteven.phone.ui.isolateLtr

/**
 * Pure bidi display-safety helpers salvaged from issue #9.
 *
 * Phone numbers, SIP addresses and line labels are LTR runs that get embedded
 * in possibly-RTL sentences. In an RTL paragraph the bidi algorithm may reorder
 * their digits/punctuation against surrounding neutrals, so these helpers
 * decide when a value needs explicit isolation and wrap it with the app's
 * existing [isolateLtr] (U+2066 LRI ... U+2069 PDI).
 *
 * Display only: the isolate marks are stripped by
 * `DialStringNormalizer.stripInvisibleBidi` before dialling and must never be
 * persisted as part of a stored number or label.
 */
object RtlDisplaySafety {

    private const val LRI = "\u2066" // LEFT-TO-RIGHT ISOLATE
    private const val PDI = "\u2069" // POP DIRECTIONAL ISOLATE
    private const val LABEL_SEPARATOR = " \u2022 "

    /** Hebrew, Arabic, Syriac, Thaana, NKo, Samaritan, Arabic supplement/extended, presentation forms. */
    private val rtlChars = Regex("[\\u0590-\\u08FF\\uFB1D-\\uFDFF\\uFE70-\\uFEFF]")

    fun containsRtl(text: String): Boolean = rtlChars.containsMatchIn(text)

    /**
     * Considered "pure LTR" for dialpad purposes when it has no RTL-range
     * characters and is plain ASCII (no non-ASCII decimal digits that could
     * create bidi ambiguity in an RTL context).
     */
    fun isPureLtrNumber(text: String): Boolean {
        if (containsRtl(text)) return false
        return text.all { it.code < 128 }
    }

    /** Safe if pure ASCII-LTR, or already isolated with LRI/PDI. */
    fun isBidiSafeLtr(text: String): Boolean {
        if (isPureLtrNumber(text)) return true
        return text.startsWith(LRI) && text.endsWith(PDI)
    }

    /** Dialpad number display: isolate mixed-direction input so RTL UI cannot reorder digits. */
    fun dialpadDisplayNumber(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return trimmed
        if (isPureLtrNumber(trimmed)) return trimmed
        if (isBidiSafeLtr(trimmed)) return trimmed
        return isolateLtr(trimmed)
    }

    /** Line-picker label: keep the name as-is, isolate the number/address segment. */
    fun linePickerDisplayLabel(nameOrLabel: String, numberOrAddress: String): String {
        val safeNumber = dialpadDisplayNumber(numberOrAddress)
        if (safeNumber.isEmpty()) return nameOrLabel
        return nameOrLabel + LABEL_SEPARATOR + safeNumber
    }

    /**
     * For display strings containing a phone/address after [LABEL_SEPARATOR],
     * require the number segment to be isolated. Strings without a segment
     * have nothing directional to isolate.
     */
    fun isBidiSafeDisplay(text: String): Boolean {
        val parts = text.split(LABEL_SEPARATOR)
        if (parts.size < 2) return true
        return isBidiSafeLtr(parts.last())
    }
}
