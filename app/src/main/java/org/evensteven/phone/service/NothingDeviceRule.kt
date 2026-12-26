package org.evensteven.phone.service

/**
 * Issue #1332: single source of truth for "is this a Nothing phone".
 *
 * Pure string rule so it can be unit-tested on the JVM without
 * Robolectric and reused by both the Glyph service and the settings UI.
 */
internal object NothingDeviceRule {

    private const val NOTHING = "Nothing"

    /** True when the maker or the brand is Nothing; some builds fill in only one of the two. */
    fun isNothingDevice(manufacturer: String?, brand: String?): Boolean =
        manufacturer?.trim().equals(NOTHING, ignoreCase = true) ||
            brand?.trim().equals(NOTHING, ignoreCase = true)
}
