package org.evensteven.counterjoin

/**
 * Code points of Unicode White_Space = Yes (Unicode 16.0.0, White_Space property,
 * `PropList.txt`). Total: 25 code points.
 *
 * These are the exact code points for which [Whitespace.isWhitespace] returns true.
 * Generated from PropList.txt 16.0.0; a U+200B zero-width space is intentionally
 * absent (it is Cf, not White_Space).
 */
private val WHITE_SPACE_CODE_POINTS = intArrayOf(
    0x0009, // CHARACTER TABULATION
    0x000A, // LINE FEED
    0x000B, // LINE TABULATION
    0x000C, // FORM FEED
    0x000D, // CARRIAGE RETURN
    0x0020, // SPACE
    0x0085, // NEXT LINE
    0x00A0, // NO-BREAK SPACE
    0x1680, // OGHAM SPACE MARK
    0x2000, // EN QUAD
    0x2001, // EM QUAD
    0x2002, // EN SPACE
    0x2003, // EM SPACE
    0x2004, // THREE-PER-EM SPACE
    0x2005, // FOUR-PER-EM SPACE
    0x2006, // SIX-PER-EM SPACE
    0x2007, // FIGURE SPACE
    0x2008, // PUNCTUATION SPACE
    0x2009, // THIN SPACE
    0x200A, // HAIR SPACE
    0x2028, // LINE SEPARATOR
    0x2029, // PARAGRAPH SEPARATOR
    0x202F, // NARROW NO-BREAK SPACE
    0x205F, // MEDIUM MATHEMATICAL SPACE
    0x3000, // IDEOGRAPHIC SPACE
)

/**
 * Unicode White_Space = Yes code point set (Unicode 16.0.0, PropList.txt).
 *
 * Total 25 code points. This is a fixed, non-locatable property: the result does not
 * depend on the default locale, the JVM default charset, or any ICU data bundled with
 * the platform, so it is deterministic across environments and versions pinned here.
 *
 * Rules (Unicode White_Space property):
 *  - Returns true for exactly the 25 code points listed above, false for everything else.
 *  - U+0009..U+000D, U+0020, U+0085, U+00A0, U+1680, U+2000..U+200A, U+2028, U+2029,
 *    U+202F, U+205F and U+3000 are whitespace.
 *  - U+200B ZERO WIDTH SPACE is NOT whitespace (it is Format/Cf), even though it looks
 *    invisible; U+FEFF BOM is likewise not whitespace. U+00AD SOFT HYPHEN is not.
 *  - Line separators U+2028/U+2029 ARE whitespace here (the algorithm's notion of
 *    "whitespace run" is Unicode White_Space, which includes them).
 *
 * No locale/ICU variance, no allocation, no exceptions; isWhitespace is a pure O(1)
 * array lookup after validation of the input code point.
 *
 * KDoc contract for consumers: callers must pass a code point (not a UTF-16 code unit);
 * a surrogate half is not a valid code point and returns false. [isWhitespace] is
 * intentionally also usable on UTF-16 code units in the degenerate sense that any
 * lone surrogate is not whitespace.
 */
object Whitespace {

    /** [1] O(1) set lookup; [0x0000..0xFFFF] only, astral code points are never whitespace. */
    private val table: BooleanArray = BooleanArray(0x10000).also { t ->
        for (cp in WHITE_SPACE_CODE_POINTS) {
            if (cp < 0x10000) t[cp] = true
        }
    }

    /**
     * Returns true if [cp] has Unicode White_Space = Yes (Unicode 16.0.0).
     *
     * @param cp a Unicode code point (0..0x10FFFF); surrogate halves are not code points
     *           and yield false.
     * @return true exactly for the 25 White_Space code points, false otherwise.
     */
    fun isWhitespace(cp: Int): Boolean {
        // White_Space is BMP-only; astral values (>0xFFFF) can never be whitespace.
        if (cp < 0 || cp > 0xFFFF) return false
        return table[cp]
    }
}