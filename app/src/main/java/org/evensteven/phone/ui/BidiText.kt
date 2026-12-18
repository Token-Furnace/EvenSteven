package org.evensteven.phone.ui

/**
 * Wraps an embedded LTR value (phone number, SIP URI, line label) in Unicode
 * first-strong isolates (U+2066 FSI … U+2069 PDI) for display inside a
 * possibly-RTL localized sentence.
 *
 * Why: in an RTL paragraph, weak-direction runs such as `+44…`, `user@host`
 * or an digits-only line label can visually swap with surrounding neutral
 * punctuation (`:`, `•`, parentheses) when interpolated into a translated
 * format string or a `"Label: $value"` join — the value reads in the wrong
 * order even though the underlying string is correct. FSI makes the bidi
 * algorithm treat the wrapped run as an isolated directional unit whose
 * direction is taken from its first strong character, so an LTR number
 * stays LTR and an RTL label stays RTL, and adjacent punctuation stays
 * with the enclosing paragraph.
 *
 * Display only: dialling never sees these marks because
 * `DialStringNormalizer.stripInvisibleBidi` removes U+2066..U+2069 (and the
 * surrounding bidi marks) before routing, and they must never be persisted
 * as part of a stored number/label.
 */
internal fun isolateLtr(value: String): String = "\u2066" + value + "\u2069"
