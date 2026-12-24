package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the GSM 03.38 default-alphabet cost model (Gsm7 helper, lane cellular #747).
 *
 * Contract (SHARED-SPLIT-ALGO.md / partA-encoding.md):
 * - basic table code point -> septetCost 1
 * - extension table code point -> septetCost 2 (ESC-prefixed on the wire; cost only)
 * - anything else (incl. ESC itself, backtick, DEL, astral emoji, combining marks) -> null
 * - isGsm7Encodable: every code point encodable (empty -> true)
 * - septets: sum of per-code-point costs, or null if any non-GSM
 */
class Gsm7Test {

    // --- full basic table (127 code points) -> cost 1 each ---

    @Test
    fun `every basic table code point costs 1 septet`() {
        val basicTable = intArrayOf(
            // 0x00-0x1F block (ESC 0x1B excluded): @ £ $ ¥ è é ù ì ò Ç LF Ø ø CR Å å
            0x0040, 0x00A3, 0x0024, 0x00A5, 0x00E8, 0x00E9, 0x00F9, 0x00EC, 0x00F2, 0x00C7,
            0x000A, 0x00D8, 0x00F8, 0x000D, 0x00C5, 0x00E5,
            // 0x10-0x1F: Δ _ Φ Γ Λ Ω Π Ψ Σ Θ Ξ (0x1B ESC excluded) Æ æ ß É
            0x0394, 0x005F, 0x03A6, 0x0393, 0x039B, 0x03A9, 0x03A0, 0x03A8, 0x03A3, 0x0398,
            0x039E, 0x00C6, 0x00E6, 0x00DF, 0x00C9,
            // 0x20-0x2F: SP ! " # ¤ % & ' ( ) * + , - . /
            0x0020, 0x0021, 0x0022, 0x0023, 0x00A4, 0x0025, 0x0026, 0x0027, 0x0028, 0x0029,
            0x002A, 0x002B, 0x002C, 0x002D, 0x002E, 0x002F,
            // 0x30-0x3F: 0-9 : ; < = > ?
            0x0030, 0x0031, 0x0032, 0x0033, 0x0034, 0x0035, 0x0036, 0x0037, 0x0038, 0x0039,
            0x003A, 0x003B, 0x003C, 0x003D, 0x003E, 0x003F,
            // 0x40-0x5A: ¡ A-Z
            0x00A1, 0x0041, 0x0042, 0x0043, 0x0044, 0x0045, 0x0046, 0x0047, 0x0048, 0x0049,
            0x004A, 0x004B, 0x004C, 0x004D, 0x004E, 0x004F, 0x0050, 0x0051, 0x0052, 0x0053,
            0x0054, 0x0055, 0x0056, 0x0057, 0x0058, 0x0059, 0x005A,
            // 0x5B-0x60: Ä Ö Ñ Ü § ¿ (backslash 0x5C is extension, not basic)
            0x00C4, 0x00D6, 0x00D1, 0x00DC, 0x00A7, 0x00BF,
            // 0x61-0x7A: a-z
            0x0061, 0x0062, 0x0063, 0x0064, 0x0065, 0x0066, 0x0067, 0x0068, 0x0069, 0x006A,
            0x006B, 0x006C, 0x006D, 0x006E, 0x006F, 0x0070, 0x0071, 0x0072, 0x0073, 0x0074,
            0x0075, 0x0076, 0x0077, 0x0078, 0x0079, 0x007A,
            // 0x7B-0x7F: ä ö ñ ü à ({ } | ~ are extension; DEL 0x7F not GSM-7)
            0x00E4, 0x00F6, 0x00F1, 0x00FC, 0x00E0
        )
        assertEquals("basic table must have 127 code points", 127, basicTable.size)
        // also verify uniqueness (a duplicate would hide a missing entry)
        assertEquals("basic table entries must be unique", 127, basicTable.toSet().size)
        for (cp in basicTable) {
            assertEquals("basic cp U+${cp.toString(16).uppercase()} must cost 1 septet", 1, Gsm7.septetCost(cp))
        }
    }

    // --- spot pins for named accented/special chars called out by the brief ---

    @Test
    fun `spot-pin named basic chars cost 1`() {
        val pinned = linkedMapOf(
            '£' to 0x00A3,
            '¥' to 0x00A5,
            'è' to 0x00E8,
            'é' to 0x00E9,
            'ù' to 0x00F9,
            'ì' to 0x00EC,
            'ò' to 0x00F2,
            'Ç' to 0x00C7,
            'Ø' to 0x00D8,
            'ø' to 0x00F8,
            'Å' to 0x00C5,
            'å' to 0x00E5,
            'Δ' to 0x0394,
            'Φ' to 0x03A6,
            'Γ' to 0x0393,
            'Λ' to 0x039B,
            'Ω' to 0x03A9,
            'Π' to 0x03A0,
            'Ψ' to 0x03A8,
            'Σ' to 0x03A3,
            'Θ' to 0x0398,
            'Ξ' to 0x039E,
            'Æ' to 0x00C6,
            'æ' to 0x00E6,
            'ß' to 0x00DF,
            'É' to 0x00C9,
            'Ä' to 0x00C4,
            'Ö' to 0x00D6,
            'Ñ' to 0x00D1,
            'Ü' to 0x00DC,
            '§' to 0x00A7,
            '¿' to 0x00BF,
            'ä' to 0x00E4,
            'ö' to 0x00F6,
            'ñ' to 0x00F1,
            'ü' to 0x00FC,
            'à' to 0x00E0,
            '@' to 0x0040,
            '$' to 0x0024
        )
        for ((ch, expectedCp) in pinned) {
            val cp = ch.code
            assertEquals("expected code point for $ch", expectedCp, cp)
            assertEquals("basic char '$ch' U+${cp.toString(16).uppercase()} must cost 1", 1, Gsm7.septetCost(cp))
        }
        // sanity: ASCII letters/digits/space also basic
        assertEquals(1, Gsm7.septetCost('A'.code))
        assertEquals(1, Gsm7.septetCost('z'.code))
        assertEquals(1, Gsm7.septetCost('0'.code))
        assertEquals(1, Gsm7.septetCost(' '.code))
        assertEquals(1, Gsm7.septetCost('\n'.code)) // LF is basic
        assertEquals(1, Gsm7.septetCost('\r'.code)) // CR is basic
    }

    // --- extension table (exactly the 10 pinned chars) -> cost 2 each ---

    @Test
    fun `extension table chars cost exactly 2 septets`() {
        val extension = linkedMapOf(
            '^' to 0x005E,
            '{' to 0x007B,
            '}' to 0x007D,
            '[' to 0x005B,
            ']' to 0x005D,
            '~' to 0x007E,
            '|' to 0x007C,
            '\\' to 0x005C,
            '€' to 0x20AC,
            '\u000C' to 0x000C // FF (form feed)
        )
        assertEquals("extension table must have exactly 10 entries", 10, extension.size)
        for ((ch, expectedCp) in extension) {
            val cp = ch.code
            assertEquals("expected code point for extension char", expectedCp, cp)
            assertEquals("extension char U+${cp.toString(16).uppercase()} must cost 2", 2, Gsm7.septetCost(cp))
        }
    }

    @Test
    fun `FF form feed is extension cost 2 and is encodable`() {
        assertEquals(2, Gsm7.septetCost(0x000C))
        assertTrue(Gsm7.isGsm7Encodable("\u000C"))
        assertEquals(2, Gsm7.septets("\u000C"))
    }

    // --- non-GSM code points -> null / not encodable ---

    @Test
    fun `non-GSM code points return null septetCost`() {
        // emoji U+1F600 (astral, outside GSM-7)
        assertNull(Gsm7.septetCost(0x1F600))
        // combining acute accent U+0301
        assertNull(Gsm7.septetCost(0x0301))
        // ESC itself is NOT a character in this model
        assertNull(Gsm7.septetCost(0x001B))
        // backtick is not in GSM-7 default alphabet
        assertNull(Gsm7.septetCost(0x0060))
        // DEL
        assertNull(Gsm7.septetCost(0x007F))
        // NUL is not in the basic table here
        assertNull(Gsm7.septetCost(0x0000))
        // a random CJK char
        assertNull(Gsm7.septetCost(0x4E2D))
        // unpaired surrogate code unit value (not a valid code point use, but API takes Int)
        assertNull(Gsm7.septetCost(0xD800))
        assertNull(Gsm7.septetCost(0xDFFF))
    }

    @Test
    fun `non-GSM chars make string not encodable`() {
        assertFalse(Gsm7.isGsm7Encodable("\uD83D\uDE00")) // U+1F600 grinning face
        assertFalse(Gsm7.isGsm7Encodable("e\u0301"))       // e + combining acute
        assertFalse(Gsm7.isGsm7Encodable("`"))              // backtick
        assertFalse(Gsm7.isGsm7Encodable("\u001B"))        // ESC
        assertFalse(Gsm7.isGsm7Encodable("\u007F"))        // DEL
    }

    // --- isGsm7Encodable true/false cases ---

    @Test
    fun `isGsm7Encodable true cases`() {
        assertTrue(Gsm7.isGsm7Encodable(""))                 // empty
        assertTrue(Gsm7.isGsm7Encodable("Hello"))            // plain ASCII basic
        assertTrue(Gsm7.isGsm7Encodable("@$"))               // basic specials
        assertTrue(Gsm7.isGsm7Encodable("£¥èéùìòÇØøÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ"))
        assertTrue(Gsm7.isGsm7Encodable("ÄÖÑÜ§¿äöñüà"))      // more basic accented
        assertTrue(Gsm7.isGsm7Encodable("0123456789"))       // digits
        assertTrue(Gsm7.isGsm7Encodable(" \n\r"))            // space, LF, CR are basic
    }

    @Test
    fun `isGsm7Encodable true for extension chars`() {
        assertTrue(Gsm7.isGsm7Encodable("^{}[]~|\\€\u000C"))
        assertTrue(Gsm7.isGsm7Encodable("Price: 10€"))
        assertTrue(Gsm7.isGsm7Encodable("a|b"))
        assertTrue(Gsm7.isGsm7Encodable("{json}"))
    }

    @Test
    fun `isGsm7Encodable false cases`() {
        assertFalse(Gsm7.isGsm7Encodable("Hello 🙂"))        // emoji
        assertFalse(Gsm7.isGsm7Encodable("café\u0301"))      // combining mark
        assertFalse(Gsm7.isGsm7Encodable("back`tick"))        // backtick
        assertFalse(Gsm7.isGsm7Encodable("tab\t?no"))         // TAB U+0009 is not in GSM-7 default alphabet
        assertFalse(Gsm7.isGsm7Encodable("line\u000B"))       // VT U+000B not in GSM-7
    }

    // --- septets sums ---

    @Test
    fun `septets sums basic only`() {
        assertEquals(0, Gsm7.septets(""))
        assertEquals(5, Gsm7.septets("Hello"))
        assertEquals(1, Gsm7.septets("@"))
        assertEquals(3, Gsm7.septets("@$ ")) // @ $ space all basic
    }

    @Test
    fun `septets sums with extension chars`() {
        // each extension char counts as 2
        assertEquals(2, Gsm7.septets("^"))
        assertEquals(2, Gsm7.septets("€"))
        assertEquals(2, Gsm7.septets("\u000C"))
        // "a^b" = 1 (a) + 2 (^) + 1 (b) = 4
        assertEquals(4, Gsm7.septets("a^b"))
        // all 10 extension chars: 10 * 2 = 20
        assertEquals(20, Gsm7.septets("^{}[]~|\\€\u000C"))
        // mixed: "Hi{}" = H(1) + i(1) + {(2) + }(2) = 6
        assertEquals(6, Gsm7.septets("Hi{}"))
    }

    @Test
    fun `septets returns null when any char is non-GSM`() {
        assertNull(Gsm7.septets("Hello 🙂"))
        assertNull(Gsm7.septets("e\u0301"))
        assertNull(Gsm7.septets("`"))
        assertNull(Gsm7.septets("\u001B"))
        // mixed: valid prefix then invalid
        assertNull(Gsm7.septets("ok\uD83D\uDE00"))
    }

    @Test
    fun `septets counts by code point not UTF-16 code unit`() {
        // All basic ASCII: 3 code points, 3 septets
        assertEquals(3, Gsm7.septets("abc"))
        // Euro is a BMP extension char: 1 code point, 1 UTF-16 code unit, 2 septets
        assertEquals(2, Gsm7.septets("€"))
        // A string that is encodable must not contain astral chars; this confirms
        // the basic case aligns with code-point iteration (no astral in GSM-7).
        val s = "A€B"
        assertEquals(1 + 2 + 1, Gsm7.septets(s))
    }
}
