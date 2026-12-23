package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.SmsLength

/** Which clause the composer counter shows; the numbers ride on [ComposerCounterLine]. */
enum class ComposerCounterKind {
    CHARACTERS,
    MULTIPLE_TEXTS,
    SPECIAL_CHARACTERS,
    BYTES,
    TOO_LONG,
    PICTURE
}

/**
 * One counter clause: [kind] plus only the numbers that clause needs.
 *
 * Plain data with no Android/Compose types, so the choice of clauses can be
 * tested without a device or a Compose runtime.
 */
data class ComposerCounterLine(
    val kind: ComposerCounterKind,
    val chars: Int = 0,
    val parts: Int = 0,
    val bytes: Int = 0,
    val limitBytes: Int = 0
)

/**
 * Chooses the counter clauses for [hint], in display order.
 *
 * A hidden hint yields no clauses. An over-limit draft yields only
 * [ComposerCounterKind.TOO_LONG]. A picture yields only
 * [ComposerCounterKind.PICTURE], with no part count. Otherwise a token line
 * with a byte limit shows bytes instead of SMS parts, a one-part text shows
 * characters, a multi-part text shows characters and parts, and non-GSM
 * characters always add the 70-per-text note. The result has at most two
 * clauses: the count clause plus the optional special-character note.
 */
fun composerCounterLines(
    hint: SmsLength.ComposerHint,
    hasPicture: Boolean = false
): List<ComposerCounterLine> {
    if (!hint.show) return emptyList()
    if (hint.overLimit) return listOf(ComposerCounterLine(ComposerCounterKind.TOO_LONG))
    if (hasPicture) return listOf(ComposerCounterLine(ComposerCounterKind.PICTURE))

    val limitBytes = hint.limitBytes
    val first = if (limitBytes != null) {
        ComposerCounterLine(
            kind = ComposerCounterKind.BYTES,
            bytes = hint.bytes,
            limitBytes = limitBytes
        )
    } else if (hint.parts <= 1) {
        ComposerCounterLine(ComposerCounterKind.CHARACTERS, chars = hint.chars)
    } else {
        ComposerCounterLine(
            kind = ComposerCounterKind.MULTIPLE_TEXTS,
            chars = hint.chars,
            parts = hint.parts
        )
    }
    return if (hint.special) {
        listOf(first, ComposerCounterLine(ComposerCounterKind.SPECIAL_CHARACTERS))
    } else {
        listOf(first)
    }
}