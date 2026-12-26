package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins Utf16.units (counter-join splitter part A helper, lane cellular #747).
 *
 * Contract (SHARED-SPLIT-ALGO.md / partA-encoding.md):
 * - returns UTF-16 code-unit count == String.length semantics
 * - a BMP code point counts as 1 unit
 * - an astral code point (surrogate pair) counts as 2 units
 */
class Utf16Test {

    @Test
    fun `empty string is 0 units`() {
        assertEquals(0, Utf16.units(""))
    }

    @Test
    fun `BMP chars count as 1 unit each`() {
        assertEquals(1, Utf16.units("A"))
        assertEquals(1, Utf16.units(" "))
        assertEquals(1, Utf16.units("€"))       // U+20AC is BMP
        assertEquals(1, Utf16.units("é"))       // U+00E9 BMP
        assertEquals(1, Utf16.units("\u0000"))  // NUL BMP
        assertEquals(1, Utf16.units("\uFFFF"))  // last BMP value
    }

    @Test
    fun `astral emoji U+1F600 counts as 2 units`() {
        val grinning = "\uD83D\uDE00" // U+1F600
        assertEquals(2, grinning.length) // sanity: Java/Kotlin UTF-16 string length
        assertEquals(2, Utf16.units(grinning))
    }

    @Test
    fun `other astral code points count as 2 units`() {
        // U+1F4A9 PILE OF POO
        val poo = String(intArrayOf(0x1F4A9), 0, 1)
        assertEquals(2, poo.length)
        assertEquals(2, Utf16.units(poo))

        // U+10000 (first astral)
        val firstAstral = String(intArrayOf(0x10000), 0, 1)
        assertEquals(2, firstAstral.length)
        assertEquals(2, Utf16.units(firstAstral))

        // U+10FFFF (last Unicode code point)
        val last = String(intArrayOf(0x10FFFF), 0, 1)
        assertEquals(2, last.length)
        assertEquals(2, Utf16.units(last))
    }

    @Test
    fun `mixed BMP and astral uses String length semantics`() {
        val s = "A\uD83D\uDE00B" // A + U+1F600 + B = 1 + 2 + 1 units
        assertEquals(4, s.length)
        assertEquals(4, Utf16.units(s))
    }

    @Test
    fun `combining mark is BMP so 1 unit`() {
        val combiningAcute = "\u0301" // U+0301
        assertEquals(1, combiningAcute.length)
        assertEquals(1, Utf16.units(combiningAcute))
        // 'e' + combining acute = 2 code points, 2 UTF-16 units
        val eAcute = "e\u0301"
        assertEquals(2, eAcute.length)
        assertEquals(2, Utf16.units(eAcute))
    }

    @Test
    fun `units matches String length for representative strings`() {
        val cases = listOf(
            "",
            "Hello",
            "Hello, world!",
            "äöüß",
            "€^{}",
            "\n\r\t",
            "A\uD83D\uDE00B\uD83D\uDE00C",
            "e\u0301\u0302", // base + 2 combining marks
            "🙂🙂🙂" // 3 astral emoji
        )
        for (s in cases) {
            assertEquals("units must equal String.length for \"$s\"", s.length, Utf16.units(s))
        }
    }

    @Test
    fun `ZWJ family emoji units equal String length`() {
        // 👨‍👩‍👧‍👦 is multiple code points joined by ZWJ (U+200D); all BMP or astral
        val family = "👨\u200D👩\u200D👧\u200D👦"
        assertEquals(family.length, Utf16.units(family))
        // Each person emoji is astral (2 units) and each ZWJ is BMP (1 unit): 2+1+2+1+2+1+2 = 11
        assertEquals(11, Utf16.units(family))
    }
}
