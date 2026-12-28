package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.DeviceContact

/**
 * Pure dialpad input state extracted from `DialpadSheet`.
 *
 * Behaviour is preserved exactly from the previous Compose implementation:
 * tapping a key appends its digit, long-pressing `0` appends `+`, and
 * long-pressing any other key appends nothing. [DialTone] replaces the
 * Android `ToneGenerator` constants so this logic stays JVM-testable with
 * no Android imports.
 */
enum class DialTone {
    DTMF_0,
    DTMF_1,
    DTMF_2,
    DTMF_3,
    DTMF_4,
    DTMF_5,
    DTMF_6,
    DTMF_7,
    DTMF_8,
    DTMF_9,
    DTMF_STAR,
    DTMF_POUND
}

/** One key on the 3x4 dialpad: the digit, its letter caption, and its DTMF [tone]. */
data class DialKeySpec(
    val digit: String,
    val letters: String,
    val tone: DialTone
)

/**
 * The `123 / 456 / 789 / *0#` key rows, exactly as previously declared in
 * `DialpadSheet`: letters `ABC DEF GHI JKL MNO PQRS TUV WXYZ`, `*` and `#`
 * with no letters, and `0` captioned `+`.
 */
val DIAL_KEY_ROWS: List<List<DialKeySpec>> = listOf(
    listOf(
        DialKeySpec("1", "", DialTone.DTMF_1),
        DialKeySpec("2", "ABC", DialTone.DTMF_2),
        DialKeySpec("3", "DEF", DialTone.DTMF_3)
    ),
    listOf(
        DialKeySpec("4", "GHI", DialTone.DTMF_4),
        DialKeySpec("5", "JKL", DialTone.DTMF_5),
        DialKeySpec("6", "MNO", DialTone.DTMF_6)
    ),
    listOf(
        DialKeySpec("7", "PQRS", DialTone.DTMF_7),
        DialKeySpec("8", "TUV", DialTone.DTMF_8),
        DialKeySpec("9", "WXYZ", DialTone.DTMF_9)
    ),
    listOf(
        DialKeySpec("*", "", DialTone.DTMF_STAR),
        DialKeySpec("0", "+", DialTone.DTMF_0),
        DialKeySpec("#", "", DialTone.DTMF_POUND)
    )
)

/** Maps a dialpad digit (`0`..`9`, `*`, `#`) to its [DialTone]; anything else maps to null. */
fun toneForDialDigit(digit: String): DialTone? = when (digit) {
    "0" -> DialTone.DTMF_0
    "1" -> DialTone.DTMF_1
    "2" -> DialTone.DTMF_2
    "3" -> DialTone.DTMF_3
    "4" -> DialTone.DTMF_4
    "5" -> DialTone.DTMF_5
    "6" -> DialTone.DTMF_6
    "7" -> DialTone.DTMF_7
    "8" -> DialTone.DTMF_8
    "9" -> DialTone.DTMF_9
    "*" -> DialTone.DTMF_STAR
    "#" -> DialTone.DTMF_POUND
    else -> null
}

/** Long-press output for a key: `"+"` iff the key is `0`, otherwise null (nothing appended). */
fun longPressDialOutput(digit: String): String? = if (digit == "0") "+" else null

/** Pure dialpad text-input transitions, mirroring the previous inline Compose state updates. */
object DialpadInput {

    /** Seed-only initial number, taken verbatim (as `rememberSaveable(initialNumber)` did). */
    fun seeded(initialNumber: String): String = initialNumber

    /** Key tap: appends [digit] to [current]. */
    fun appendDigit(current: String, digit: String): String = current + digit

    /** Key long-press: appends the [longPressDialOutput] for [digit], or leaves [current] unchanged. */
    fun appendLongPress(current: String, digit: String): String {
        val output = longPressDialOutput(digit)
        return if (output != null) current + output else current
    }

    /** Backspace tap: drops the last character (a no-op on an empty string). */
    fun backspace(current: String): String = current.dropLast(1)

    /** Toggles between numeric keypad mode and the ABC soft-keyboard mode. */
    fun toggleKeyboardMode(current: Boolean): Boolean = !current
}

/**
 * T9 quick matches for [number], preserving the previous `DialpadSheet` behaviour exactly:
 * `digits = DeviceContact.searchDigits(number, dialpadOnly = true)`; if `digits.length < 2`
 * there are no matches; otherwise the first [limit] contacts (default 2) for which
 * `digitsOnly.contains(digits) || t9Name.contains(digits)`.
 */
fun quickContactMatches(
    number: String,
    contacts: List<DeviceContact>,
    limit: Int = 2
): List<DeviceContact> {
    val digits = DeviceContact.searchDigits(number, dialpadOnly = true)
    if (digits.length < 2 || limit <= 0) return emptyList()
    val query = DeviceContact.nationalDigits(digits)
    val matches = mutableListOf<DeviceContact>()
    for (contact in contacts) {
        // Match the typed (trunk-normalized) digits against BOTH:
        //   a) the contact's trunk-normalized digits (handles "+44 7400..." vs "07400...")
        //   b) the contact's literal digits (handles stored "07123456" typed "07", where
        //      normalization stripped the stored leading zero but kept the query's).
        // Unidirectional: contact contains query. The reverse (query contains contact)
        // is NOT checked — that would over-match bob ("2025550101" is a substring of
        // Alice's "+12025550101").
        val contactDigits = DeviceContact.nationalDigits(contact.digitsOnly)
        if ((contactDigits.contains(query) || contact.digitsOnly.contains(query))
            || contact.t9Name.contains(digits)) {
            matches.add(contact)
            if (matches.size >= limit) break
        }
    }
    return matches
}

/**
 * Display name for a dialled (already trimmed) number: the name of the first quick match
 * whose number equals [trimmedNumber], or [trimmedNumber] itself when there is none.
 */
fun dialDisplayName(trimmedNumber: String, quickMatches: List<DeviceContact>): String =
    quickMatches.firstOrNull { it.number == trimmedNumber }?.name ?: trimmedNumber
