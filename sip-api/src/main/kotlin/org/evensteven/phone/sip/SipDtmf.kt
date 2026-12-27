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
fun normalizeSipDtmf(digit: Char): Char? = DtmfPolicy.normalize(digit)

/**
 * Pure held-call DTMF guard (issue #58 step 3).
 *
 * Android-free so the semantics are unit-testable without a running engine,
 * in the style of [EncryptionGuard]/[RelayTerminationPolicy]. Callers own
 * the per-call held flag and all logging/send plumbing; this object only
 * decides. While a call is held, Linphone reports success from `sendDtmf`
 * yet transmits nothing, so the refusal must happen before any SDK/port
 * call — never rely on the send result to surface a held press.
 */
object DtmfHoldGuard {

    enum class Decision {
        Send,
        RefuseHeld,
    }

    fun decide(held: Boolean): Decision =
        if (held) Decision.RefuseHeld else Decision.Send
}

/**
 * Never retry a tone or include keypad input or native error text in logs.
 * Returns true only when the normalized digit was accepted by the send.
 *
 * A held target call ([held], supplied from the engine's own hold tracking)
 * is refused before [send] runs: exactly one digit-free refusal line per
 * press and a false (not-sent) result, even if the underlying SDK would
 * report acceptance while paused.
 *
 * An ended target call ([ended], supplied from the engine's ended-tombstone
 * tracking) is refused before [send] runs: exactly one digit-free refusal
 * line per press and a false (not-sent) result, even if the underlying SDK
 * would report acceptance while the call is being torn down. This is
 * distinct from held refusal: ended means the call has been removed from
 * the registry (call ended), not merely put on hold.
 */
fun VoipEngineListener.sendDtmfOnce(
    digit: Char,
    held: Boolean = false,
    ended: Boolean = false,
    send: (Char) -> Boolean,
): Boolean {
    if (DtmfHoldGuard.decide(held) == DtmfHoldGuard.Decision.RefuseHeld) {
        onSipLog("DTMF refused: call on hold")
        return false
    }
    if (ended) {
        onSipLog("DTMF refused: call ended")
        return false
    }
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
