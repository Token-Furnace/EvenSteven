package org.evensteven.phone.model

/**
 * Call-history and contact records moved from app UnifiedCall.kt for
 * :core-model (#11 slice). No Compose runtime here, so the former
 * stability annotation is dropped; equality and hash semantics are
 * unchanged.
 */

data class ConferenceLeg(
    val callId: String,
    val ended: Boolean = false
)

data class UnifiedCallRecord(
    val uniqueKey: String,
    val localDbId: Long? = null,
    val systemCallLogId: Long? = null,
    val transportType: CallTransportType,
    val lineId: CallLineId?,
    val lineLabel: String,
    val remoteNumber: String,
    val remoteName: String,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    val direction: CallDirection,
    val timestampMs: Long,
    val durationSec: Long,
    val personalLabel: String? = null,
    /** Name of the screening reason when EvenSteven itself blocked this call. */
    val blockReason: String? = null,
    /**
     * Additive and defaulted, last for positional compatibility: persisted SIP
     * history stores only direction and name source, so legacy rows decode
     * with [CallOutcome.UNKNOWN].
     */
    val outcome: CallOutcome = CallOutcome.UNKNOWN,
    /**
     * Additive and defaulted, last for positional compatibility: the raw
     * failure cause chain captured at end, mirrored 1:1 from svc-e's
     * CauseChain as pure primitives. Null when the call did not fail.
     */
    val failureFields: CallFailureFields? = null,
    /**
     * Additive and defaulted, last for positional compatibility: the verbatim
     * row/list text for this failed call (exactly what OS/network reported,
     * never empty when present). Null when the call did not fail.
     */
    val failureVerbatim: String? = null,
    /**
     * Additive and defaulted, last for positional compatibility: the main
     * reason line for this failed call, exactly as reported
     * ([CallFailureDisplay.reasonMain]). Null when the call did not fail or no
     * reason is known.
     */
    val failureReasonMain: String? = null,
    /**
     * Additive and defaulted, last for positional compatibility: the small
     * code line shown under the main reason ([CallFailureDisplay.codeLine]).
     * Null when the call did not fail or no code is known.
     */
    val failureCodeLine: String? = null,
    /**
     * The name the far end sent for itself (#1489), kept apart from
     * [remoteName] so a saved contact name never hides it. Draw it only with a
     * label. Null when none is known. Last for positional compatibility.
     */
    val sentName: String? = null
) {
    val initialChar: String = remoteName.ifBlank { remoteNumber }
        .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
}

data class DeviceContact(
    val id: String,
    val name: String,
    val number: String,
    val photoUri: String? = null,
    val contactId: Long? = null,
    val digitsOnly: String = numberIndex(number),
    val t9Name: String = toT9Key(name),
    val sourceCall: UnifiedCallRecord? = null,
    val numberTypeLabel: String? = null,
    val isDefaultNumber: Boolean = false
) {
    val initialChar: String = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"

    companion object {
        fun numberIndex(number: String): String =
            searchDigits(number.substringBefore('@').substringBefore(';').substringBefore('?'))

        // Search indexes only. Never rewrite the stored or dialed address.
        fun searchDigits(text: String, dialpadOnly: Boolean = false): String = buildString(text.length) {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                val digit = Character.digit(cp, 10)
                if (digit >= 0) append(digit)
                else if (dialpadOnly && cp !in listOf('+'.code, '*'.code, '#'.code)) return ""
            }
        }

        /**
         * Digits suitable for contact matching: the digit index with a single leading domestic
         * trunk zero removed. An international form "+CC NATIONAL" digit-indexes to
         * `cc + NATIONAL`, which already ends with the national digits, so stripping one leading
         * trunk "0" from a national form "0 NATIONAL..." makes both forms compare equal by
         * containment — no country table needed. Search index only; never rewrites the stored or
         * dialled address.
         */
        fun nationalDigits(digits: String): String =
            // Strip one leading domestic trunk zero only when a meaningful
            // multi-digit remainder stays (length >= 2). Otherwise "07" -> "7"
            // would match any number containing "7", and "0" -> "" matches
            // everything.
            if (digits.startsWith("0") && digits.length > 2) digits.drop(1) else digits

        fun toT9Key(text: String): String = buildString(text.length) {
            val normalized = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            var i = 0
            while (i < normalized.length) {
                val cp = normalized.codePointAt(i)
                i += Character.charCount(cp)
                val digit = Character.digit(cp, 10)
                when {
                    digit >= 0 -> append(digit)
                    cp > Char.MAX_VALUE.code -> if (Character.isLetter(cp)) append('|')
                    else -> when (val ch = cp.toChar()) {
                        in 'a'..'c', 'а', 'б', 'в', 'г', 'ґ' -> append('2')
                        in 'd'..'f', 'д', 'е', 'є', 'ж', 'з' -> append('3')
                        in 'g'..'i', 'и', 'і', 'к', 'л' -> append('4')
                        in 'j'..'l', 'м', 'н', 'о', 'п' -> append('5')
                        in 'm'..'o', 'р', 'с', 'т', 'у' -> append('6')
                        in 'p'..'s', 'ф', 'х', 'ц', 'ч' -> append('7')
                        in 't'..'v', 'ш', 'щ', 'ъ', 'ы', 'ь' -> append('8')
                        in 'w'..'z', 'э', 'ю', 'я' -> append('9')
                        // Never join keypad matches across an unmapped letter.
                        else -> if (ch.isLetter()) append('|')
                    }
                }
            }
        }
    }
}
