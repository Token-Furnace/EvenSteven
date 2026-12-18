package org.evensteven.phone.sip

/**
 * Single SIP DTMF keypad alphabet/policy (issue #58).
 *
 * Accepted (ASCII only): `0`-`9`, `*`, `#`, `A`-`D`. Lowercase `a`-`d` are
 * normalized to uppercase `A`-`D`. This preserves the alphabet accepted by the
 * SIP engines today (baresip uppercased and forwarded ASCII letters/digits/symbols;
 * Linphone forwarded the character) intersected to an explicit ASCII keypad set,
 * so non-ASCII digits (e.g. fullwidth `５`) and all other symbols are rejected.
 *
 * Pure function: no logging, no side effects, no digit values in any message.
 * Callers must refuse a `null` result before reaching native/SDK code.
 */
object DtmfPolicy {
    fun normalize(raw: Char): Char? = when (raw) {
        in '0'..'9', '*', '#', in 'A'..'D' -> raw
        in 'a'..'d' -> raw.uppercaseChar()
        else -> null
    }
}
