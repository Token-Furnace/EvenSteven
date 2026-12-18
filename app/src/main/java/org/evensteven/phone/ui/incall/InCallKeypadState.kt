package org.evensteven.phone.ui.incall

/**
 * Pure DTMF keypad data/state extracted from InCallActivity.
 *
 * No Android or Compose dependencies: the UI layer owns rendering, haptics and
 * sending, and delegates key validity, buffering and call-replacement resets here.
 */

/** Keypad rows exactly as rendered by the in-call DTMF keypad, top to bottom. */
val DTMF_KEYPAD_ROWS: List<List<Char>> = listOf(
    listOf('1', '2', '3'),
    listOf('4', '5', '6'),
    listOf('7', '8', '9'),
    listOf('*', '0', '#')
)

/** All DTMF keys in row-major order: 1..9, *, 0, #. */
val DTMF_KEYS: List<Char> = DTMF_KEYPAD_ROWS.flatten()

/** True only for the characters the in-call keypad can produce: 0-9, * and #. */
fun isValidDtmfDigit(digit: Char): Boolean =
    digit in '0'..'9' || digit == '*' || digit == '#'

/** Drops every character that is not a valid DTMF digit. Null becomes empty. */
fun sanitizeDtmfDigits(text: String?): String =
    text?.filter(::isValidDtmfDigit).orEmpty()

/** Pure string form of appending one digit: invalid digits leave [currentText] unchanged. */
fun dtmfTextAfterAppend(currentText: String, digit: Char): String =
    if (isValidDtmfDigit(digit)) currentText + digit else currentText

/**
 * Pure string form of the call-replacement reset: typed digits survive only while
 * the call id is unchanged. A different [newCallId] (a replaced call) clears them.
 */
fun dtmfTextForCall(currentText: String, previousCallId: String, newCallId: String): String =
    if (previousCallId == newCallId) currentText else ""

/** Saveable snapshot of a [DtmfBuffer] for activity recreation. */
data class DtmfBufferSnapshot(
    val callId: String = "",
    val text: String = ""
)

/**
 * Full in-call recreation snapshot: the bound call, its typed DTMF digits and
 * whether the keypad was open. Restore the digits stale-guarded with
 * InCallLogic.restoreSnapshot(snapshot, currentCallId).
 */
data class InCallSnapshot(
    val callId: String,
    val dtmfTyped: String,
    val showKeypad: Boolean
)

/**
 * Immutable DTMF buffer bound to one call (FROZEN lead decision).
 *
 * Invariants mirroring the original `remember(call.callId)` state:
 * - only valid DTMF digits (0-9, *, #) are ever stored; constructor text is sanitized;
 * - changing the call id resets the buffer to empty (call replacement);
 * - [snapshot]/[restore] carry the buffer across recreation for the same call,
 *   and discard it when the restored snapshot belongs to a replaced call.
 */
class DtmfBuffer(
    val callId: String = "",
    initialText: String = ""
) {
    val text: String = sanitizeDtmfDigits(initialText)

    val isEmpty: Boolean get() = text.isEmpty()
    val length: Int get() = text.length

    /** Returns a buffer with [digit] appended, or this buffer unchanged if invalid. */
    fun append(digit: Char): DtmfBuffer =
        if (isValidDtmfDigit(digit)) DtmfBuffer(callId, text + digit) else this

    /** Returns a buffer with each valid digit of [digits] appended, in order. */
    fun append(digits: String): DtmfBuffer =
        digits.fold(this) { buffer, digit -> buffer.append(digit) }

    /** Empty buffer for [newCallId] if the call changed, otherwise this buffer. */
    fun onCallIdChanged(newCallId: String): DtmfBuffer =
        if (newCallId == callId) this else DtmfBuffer(newCallId)

    /** Alias for [onCallIdChanged]: the buffer belonging to [newCallId]. */
    fun forCall(newCallId: String): DtmfBuffer = onCallIdChanged(newCallId)

    /** Alias for [onCallIdChanged] (test-peer proposed name). */
    fun onCallChanged(newCallId: String): DtmfBuffer = onCallIdChanged(newCallId)

    /** Empty buffer still bound to the same call. */
    fun reset(): DtmfBuffer = DtmfBuffer(callId)

    fun snapshot(): DtmfBufferSnapshot = DtmfBufferSnapshot(callId, text)

    /** Full recreation snapshot (call + typed digits + keypad visibility). */
    fun snapshotState(showKeypad: Boolean): InCallSnapshot =
        InCallSnapshot(callId = callId, dtmfTyped = text, showKeypad = showKeypad)

    override fun equals(other: Any?): Boolean =
        other is DtmfBuffer && callId == other.callId && text == other.text

    override fun hashCode(): Int = 31 * callId.hashCode() + text.hashCode()

    // Never interpolate dialed digits: this string must stay safe to log (#58).
    override fun toString(): String = "DtmfBuffer(callId=$callId, text=<redacted>)"

    companion object {
        /**
         * Restores [snapshot] for [currentCallId] (defaults to the snapshot's own call).
         * If the snapshot's call differs from [currentCallId] it is stale (the call was
         * replaced while the activity was recreated) and an empty buffer for
         * [currentCallId] is returned instead.
         */
        fun restore(
            snapshot: DtmfBufferSnapshot?,
            currentCallId: String = snapshot?.callId ?: ""
        ): DtmfBuffer {
            if (snapshot == null || snapshot.callId != currentCallId) {
                return DtmfBuffer(currentCallId)
            }
            return DtmfBuffer(currentCallId, snapshot.text)
        }
    }
}
