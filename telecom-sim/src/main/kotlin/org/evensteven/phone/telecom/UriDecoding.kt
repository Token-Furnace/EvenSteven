package org.evensteven.phone.telecom



/**
 * Pure-JVM counterpart of `android.net.Uri.decode` for the cellular
 * number path (issue #17 slice 25), ground-truthed by the pinned
 * capture artifacts in `src/test/resources/uri-decode-oracle/`
 * (physical S20/API33 + S25/API37, agreeing 54/54 with the API36
 * emulator rehearsal; see scripts/check_uri_decode_oracle.py).
 *
 * Semantics pinned by those captures (ORACLE2 §4.1 fills):
 * - literal '+' stays '+' (no space conversion);
 * - single-pass: decoded escape bytes are never rescanned;
 * - no trimming;
 * - literal chars are appended as chars (segment-aware), so unpaired
 *   surrogates in literal text survive (P44/P44b);
 * - consecutive %XX bytes flush as one UTF-8 run through a manual
 *   decoder (U+FFFD per maximal subpart; see flushEscapeBytes);
 * - invalid escapes (probed P12-P15/P19/P20/P38-P40): truncated at end
 *   of input -> one U+FFFD, rest consumed; first following char not
 *   hex -> U+FFFD + U+0000, both consumed; first hex + second not
 *   hex -> U+FFFD + char(hex value of first), all three consumed.
 *   Two readings fit every probed row; they diverge only on the
 *   unprobed trailing shape '%' + single non-hex char at end of
 *   input (e.g. "%G"): this kernel emits one U+FFFD there
 *   (extrapolating the probed truncated fills), the AOSP-structured
 *   reading emits U+FFFD+U+0000.
 */
fun decodeNumber(schemeSpecificPart: String): String {
    if (schemeSpecificPart.isEmpty()) return ""
    val out = StringBuilder()
    val escapeBytes = mutableListOf<Byte>()
    fun flush() {
        if (escapeBytes.isNotEmpty()) {
            out.append(flushEscapeBytes(escapeBytes.toByteArray()))
            escapeBytes.clear()
        }
    }
    var i = 0
    while (i < schemeSpecificPart.length) {
        val c = schemeSpecificPart[i]
        if (c == '%' && i + 2 < schemeSpecificPart.length &&
            isHex(schemeSpecificPart[i + 1]) && isHex(schemeSpecificPart[i + 2])
        ) {
            escapeBytes.add(
                ((hexValue(schemeSpecificPart[i + 1]) shl 4) or
                    hexValue(schemeSpecificPart[i + 2])).toByte()
            )
            i += 3
            continue
        }
        flush()
        if (c == '%') {
            when {
                i + 1 >= schemeSpecificPart.length -> {
                    out.append('\uFFFD')
                    i += 1
                }
                i + 2 >= schemeSpecificPart.length -> {
                    out.append('\uFFFD')
                    i += 2
                }
                !isHex(schemeSpecificPart[i + 1]) -> {
                    out.append('\uFFFD')
                    out.append('\u0000')
                    i += 2
                }
                else -> {
                    out.append('\uFFFD')
                    out.append(hexValue(schemeSpecificPart[i + 1]).toChar())
                    i += 3
                }
            }
        } else {
            out.append(c)
            i += 1
        }
    }
    flush()
    return out.toString()
}

/**
 * Decodes one run of %XX bytes as UTF-8 with U+FFFD replacement.
 * Segmentation is manual (Unicode Table 3-7 well-formed ranges,
 * maximal-subpart consumption on error) because the pinned captures
 * do not match java.nio's decoder: e.g. %ED%A0%80 is three U+FFFD
 * on device (ED's second byte must be 80-9F, so each byte replaces
 * separately) where java.nio consumes all three bytes as one
 * malformed unit (one U+FFFD). Verified against every malformed
 * pinned row (P21/P22/P29-P34, P41): %E2%82%28 -> U+FFFD+'(',
 * %C0%80 -> 2xU+FFFD, %F4%90%80%80 -> 4xU+FFFD.
 */
private fun flushEscapeBytes(bytes: ByteArray): String {
    fun b(offset: Int): Int =
        if (offset < bytes.size) bytes[offset].toInt() and 0xFF else -1
    val out = StringBuilder()
    var i = 0
    while (i < bytes.size) {
        val b0 = b(i)
        when {
            b0 < 0x80 -> {
                out.append(b0.toChar())
                i += 1
            }
            b0 in 0xC2..0xDF -> {
                val b1 = b(i + 1)
                if (b1 in 0x80..0xBF) {
                    out.appendCodePoint(((b0 and 0x1F) shl 6) or (b1 and 0x3F))
                    i += 2
                } else {
                    out.append('\uFFFD')
                    i += 1
                }
            }
            b0 in 0xE0..0xEF -> {
                val lo = if (b0 == 0xE0) 0xA0 else 0x80
                val hi = if (b0 == 0xED) 0x9F else 0xBF
                val b1 = b(i + 1)
                if (b1 !in lo..hi) {
                    out.append('\uFFFD')
                    i += 1
                } else {
                    val b2 = b(i + 2)
                    if (b2 !in 0x80..0xBF) {
                        out.append('\uFFFD')
                        i += 2
                    } else {
                        out.appendCodePoint(
                            ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                        )
                        i += 3
                    }
                }
            }
            b0 in 0xF0..0xF4 -> {
                val lo = if (b0 == 0xF0) 0x90 else 0x80
                val hi = if (b0 == 0xF4) 0x8F else 0xBF
                val b1 = b(i + 1)
                if (b1 !in lo..hi) {
                    out.append('\uFFFD')
                    i += 1
                } else {
                    val b2 = b(i + 2)
                    if (b2 !in 0x80..0xBF) {
                        out.append('\uFFFD')
                        i += 2
                    } else {
                        val b3 = b(i + 3)
                        if (b3 !in 0x80..0xBF) {
                            out.append('\uFFFD')
                            i += 3
                        } else {
                            out.appendCodePoint(
                                ((b0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or
                                    ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
                            )
                            i += 4
                        }
                    }
                }
            }
            else -> {
                // 80-C1 / F5-FF: lone continuation or invalid lead.
                out.append('\uFFFD')
                i += 1
            }
        }
    }
    return out.toString()
}

private fun isHex(c: Char): Boolean =
    c in '0'..'9' || c in 'A'..'F' || c in 'a'..'f'

private fun hexValue(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'A'..'F' -> c - 'A' + 10
    else -> c - 'a' + 10
}
