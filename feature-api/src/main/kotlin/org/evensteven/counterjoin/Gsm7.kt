package org.evensteven.counterjoin

/**
 * GSM 03.38 / 3GPP TS 23.038 7-bit default alphabet cost model (part A helper, lane cellular #747).
 *
 * Basic table = the default alphabet's 128 positions minus the ESC (0x1B) escape control, which is
 * NOT a character here (the seat job pins: do not include U+001B ESC as char). Every basic code point
 * costs 1 septet. Extension table = the 10 pinned code points, each 2 septets (ESC-prefixed in the
 * wire format; cost only, no encoding here). Anything else (including ESC itself, backtick U+0060,
 * DEL U+007F, unpaired surrogates) is null / not GSM-7 encodable.
 *
 * Public surface is frozen: [isGsm7Encodable], [septetCost], [septets] only.
 */
object Gsm7 {

    /** Basic-table code points, 1 septet each (127 code points). */
    private val BASIC_TABLE: Set<Int> = setOf(
        // positions 0x00-0x1F (ESC 0x1B excluded)
        0x0040, 0x00A3, 0x0024, 0x00A5, 0x00E8, 0x00E9, 0x00F9, 0x00EC, 0x00F2, 0x00C7,
        0x000A, 0x00D8, 0x00F8, 0x000D, 0x00C5, 0x00E5,
        0x0394, 0x005F, 0x03A6, 0x0393, 0x039B, 0x03A9, 0x03A0, 0x03A8, 0x03A3, 0x0398,
        0x039E, 0x00C6, 0x00E6, 0x00DF, 0x00C9,
        // positions 0x20-0x3F
        0x0020, 0x0021, 0x0022, 0x0023, 0x00A4, 0x0025, 0x0026, 0x0027, 0x0028, 0x0029,
        0x002A, 0x002B, 0x002C, 0x002D, 0x002E, 0x002F, 0x0030, 0x0031, 0x0032, 0x0033,
        0x0034, 0x0035, 0x0036, 0x0037, 0x0038, 0x0039, 0x003A, 0x003B, 0x003C, 0x003D,
        0x003E, 0x003F,
        // position 0x40 and A-Z
        0x00A1, 0x0041, 0x0042, 0x0043, 0x0044, 0x0045, 0x0046, 0x0047, 0x0048, 0x0049,
        0x004A, 0x004B, 0x004C, 0x004D, 0x004E, 0x004F, 0x0050, 0x0051, 0x0052, 0x0053,
        0x0054, 0x0055, 0x0056, 0x0057, 0x0058, 0x0059, 0x005A,
        // positions 0x5B-0x60
        0x00C4, 0x00D6, 0x00D1, 0x00DC, 0x00A7, 0x00BF,
        // a-z
        0x0061, 0x0062, 0x0063, 0x0064, 0x0065, 0x0066, 0x0067, 0x0068, 0x0069, 0x006A,
        0x006B, 0x006C, 0x006D, 0x006E, 0x006F, 0x0070, 0x0071, 0x0072, 0x0073, 0x0074,
        0x0075, 0x0076, 0x0077, 0x0078, 0x0079, 0x007A,
        // positions 0x7B-0x7F
        0x00E4, 0x00F6, 0x00F1, 0x00FC, 0x00E0
    )

    /** Extension-table code points, 2 septets each (pinned: ^ { } [ ] ~ | \ € FF only). */
    private val EXTENSION_TABLE: Set<Int> = setOf(
        0x005E, 0x007B, 0x007D, 0x005B, 0x005D, 0x007E, 0x007C, 0x005C, 0x20AC, 0x000C
    )

    /**
     * 1 for a basic-table code point, 2 for an extension-table code point, null if not GSM-7.
     */
    fun septetCost(cp: Int): Int? = when {
        cp in BASIC_TABLE -> 1
        cp in EXTENSION_TABLE -> 2
        else -> null
    }

    /**
     * True iff every code point of [text] is GSM-7 basic or extension (empty text -> true).
     */
    fun isGsm7Encodable(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (septetCost(cp) == null) return false
            i += Character.charCount(cp)
        }
        return true
    }

    /**
     * Sum of [septetCost] over the code points of [text]; null if any code point is not GSM-7.
     */
    fun septets(text: String): Int? {
        var total = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val cost = septetCost(cp) ?: return null
            total += cost
            i += Character.charCount(cp)
        }
        return total
    }
}
