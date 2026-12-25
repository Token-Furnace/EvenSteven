package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins Whitespace.isWhitespace (Unicode White_Space=Yes, Unicode 16.0.0, PropList.txt)
 * for the counter-join splitter part A helper (lane cellular #747).
 *
 * Contract:
 * - returns true for exactly the 25 White_Space code points
 * - returns false for everything else (including U+200B, U+FEFF, U+001C and all neighbors)
 * - deterministic, no locale/ICU dependence
 */
class WhitespaceTest {

    // The exact 25 Unicode White_Space=Yes code points (Unicode 16.0.0, PropList.txt).
    private val whiteSpaceCodePoints = intArrayOf(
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
        0x3000  // IDEOGRAPHIC SPACE
    )

    @Test
    fun `exactly 25 white space code points`() {
        assertEquals(25, whiteSpaceCodePoints.size)
        assertEquals("must be unique", 25, whiteSpaceCodePoints.toSet().size)
    }

    @Test
    fun `all 25 White_Space code points return true`() {
        for (cp in whiteSpaceCodePoints) {
            assertTrue("U+${cp.toString(16).uppercase().padStart(4, '0')} must be whitespace", Whitespace.isWhitespace(cp))
        }
    }

    @Test
    fun `named whitespace chars return true`() {
        assertTrue(Whitespace.isWhitespace('\t'.code))      // U+0009
        assertTrue(Whitespace.isWhitespace('\n'.code))      // U+000A
        assertTrue(Whitespace.isWhitespace(0x000B))         // VT
        assertTrue(Whitespace.isWhitespace('\u000C'.code))  // FF
        assertTrue(Whitespace.isWhitespace('\r'.code))      // U+000D
        assertTrue(Whitespace.isWhitespace(' '.code))       // U+0020
        assertTrue(Whitespace.isWhitespace(0x0085))         // NEL
        assertTrue(Whitespace.isWhitespace(0x00A0))         // NBSP
        assertTrue(Whitespace.isWhitespace(0x1680))         // OGHAM SPACE MARK
        assertTrue(Whitespace.isWhitespace(0x2028))         // LINE SEPARATOR
        assertTrue(Whitespace.isWhitespace(0x2029))         // PARAGRAPH SEPARATOR
        assertTrue(Whitespace.isWhitespace(0x3000))         // IDEOGRAPHIC SPACE
    }

    @Test
    fun `explicitly named non-whitespace code points return false`() {
        // called out by the brief:
        assertFalse("U+200B ZERO WIDTH SPACE is not White_Space", Whitespace.isWhitespace(0x200B))
        assertFalse("U+FEFF BOM is not White_Space", Whitespace.isWhitespace(0xFEFF))
        assertFalse("U+001C FILE SEPARATOR is not White_Space", Whitespace.isWhitespace(0x001C))
    }

    @Test
    fun `neighbors of whitespace ranges return false`() {
        val nonWhitespaceNeighbors = intArrayOf(
            0x0008, // below TAB
            0x000E, // above CR
            0x001F, // below SPACE
            0x0021, // above SPACE ('!')
            0x0084, // below NEL
            0x0086, // above NEL
            0x009F, // below NBSP
            0x00A1, // above NBSP (inverted !)
            0x167F, // below OGHAM SPACE MARK
            0x1681, // above OGHAM SPACE MARK
            0x1FFF, // below EN QUAD block
            0x200B, // ZERO WIDTH SPACE (just above HAIR SPACE)
            0x200C, // ZERO WIDTH NON-JOINER
            0x200D, // ZERO WIDTH JOINER
            0x200E, // LRM
            0x200F, // RLM
            0x2027, // below LINE SEPARATOR
            0x202A, // above PARAGRAPH SEPARATOR
            0x202E, // above NNBSP neighborhood
            0x2030, // above NARROW NO-BREAK SPACE
            0x205E, // below MMSP
            0x2060, // above MMSP
            0x2FFF, // below IDEOGRAPHIC SPACE
            0x3001, // above IDEOGRAPHIC SPACE
            0x00AD, // SOFT HYPHEN (format, not whitespace)
            0x180E, // MONGOLIAN VOWEL SEPARATOR (was whitespace historically; not in Unicode 16.0 White_Space)
            0x0000, // NUL
            0x007F  // DEL
        )
        for (cp in nonWhitespaceNeighbors) {
            assertFalse("U+${cp.toString(16).uppercase().padStart(4, '0')} must NOT be whitespace", Whitespace.isWhitespace(cp))
        }
    }

    @Test
    fun `ASCII letters digits and punctuation are not whitespace`() {
        for (c in 'A'..'Z') assertFalse(Whitespace.isWhitespace(c.code))
        for (c in 'a'..'z') assertFalse(Whitespace.isWhitespace(c.code))
        for (c in '0'..'9') assertFalse(Whitespace.isWhitespace(c.code))
        for (c in listOf('!', '"', '#', '$', '%', '&', '\'', '(', ')', '*', '+', ',', '-', '.', '/', ':', ';', '<', '=', '>', '?', '@', '[', '\\', ']', '^', '_', '`', '{', '|', '}', '~')) {
            assertFalse("'$c' must not be whitespace", Whitespace.isWhitespace(c.code))
        }
    }

    @Test
    fun `surrogate halves and out-of-range return false`() {
        assertFalse(Whitespace.isWhitespace(0xD800)) // high surrogate start
        assertFalse(Whitespace.isWhitespace(0xDBFF)) // high surrogate end
        assertFalse(Whitespace.isWhitespace(0xDC00)) // low surrogate start
        assertFalse(Whitespace.isWhitespace(0xDFFF)) // low surrogate end
        assertFalse(Whitespace.isWhitespace(-1))
        assertFalse(Whitespace.isWhitespace(Int.MIN_VALUE))
        assertFalse(Whitespace.isWhitespace(0x10000))  // first astral (White_Space is BMP-only)
        assertFalse(Whitespace.isWhitespace(0x1F600))  // emoji
        assertFalse(Whitespace.isWhitespace(Int.MAX_VALUE))
    }

    @Test
    fun `every BMP code point classified consistently with the 25-point set`() {
        val wsSet = whiteSpaceCodePoints.toSet()
        for (cp in 0..0xFFFF) {
            val expected = cp in wsSet
            val actual = Whitespace.isWhitespace(cp)
            if (actual != expected) {
                throw AssertionError(
                    "Mismatch at U+${cp.toString(16).uppercase().padStart(4, '0')}: expected $expected but was $actual"
                )
            }
        }
    }
}
