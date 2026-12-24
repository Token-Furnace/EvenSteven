package org.evensteven.counterjoin

/** UTF-16 code-unit count utility for counter-join splitter.
 *  Returns the number of UTF-16 code units (i.e. String.length in Kotlin),
 *  which equals 2 for astral code points (surrogate pairs) and 1 for BMP characters.
 *
 *  Rule ref: Unicode Technical Standard #16, §2.
 */
object Utf16 {

    /** Returns the UTF-16 code-unit count of the given text.
     *  In Kotlin, String.length is defined as the number of UTF-16 code units.
     *
     *  Rule ref: Unicode Technical Standard #16, double-surrogate convention.
     */
    fun units(text: String): Int {
        return text.length
    }
}