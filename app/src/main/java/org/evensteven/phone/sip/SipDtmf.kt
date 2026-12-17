package org.evensteven.phone.sip

/**
 * Per-transport DTMF alphabets (issue #58) — deliberately NOT unified:
 *
 * - SIP: `0-9 * # A-D`, with `a-d` normalized to uppercase (see [normalizeSipDtmf]).
 * - Cellular / in-call UI: `0-9 * #` only; A-D are rejected there
 *   (CellularDtmf.send, InCallKeypadState.isValidDtmfDigit).
 *
 * SIP A-D is reachable only via Telecom `onPlayDtmfTone` -> `sendSipDtmf`; the
 * 12-key in-app keypad cannot produce it. Keep this table explicit rather than
 * forcing one alphabet onto every transport.
 */

/**
 * Pure SIP alphabet check delegated to [DtmfPolicy] (single source of truth).
 * `0-9`, `*`, `#`, `A-D` pass through unchanged and `a-d` uppercases to `A-D`.
 * Everything else (including non-ASCII digits such as fullwidth `５`) returns null.
 * Logs nothing; callers own log wording.
 */
internal fun normalizeSipDtmf(digit: Char): Char? = DtmfPolicy.normalize(digit)

/**
 * Never retry a tone or include keypad input or native error text in logs.
 * Returns true only when the normalized digit was accepted by the send.
 */
internal fun VoipEngineListener.sendDtmfOnce(digit: Char, send: (Char) -> Boolean): Boolean {
    val tone = DtmfPolicy.normalize(digit)
    if (tone == null) {
        onSipLog("SIP: invalid DTMF digit")
        return false
    }
    val accepted = try {
        send(tone)
    } catch (_: Exception) {
        false
    }
    if (!accepted) onSipLog("DTMF send failed")
    return accepted
}
