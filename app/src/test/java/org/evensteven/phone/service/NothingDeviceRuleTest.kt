// app/src/test/java/org/evensteven/phone/service/NothingDeviceRuleTest.kt
package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1332: the Glyph gate must key off the OEM, not the settings screen. */
class NothingDeviceRuleTest {

    @Test
    fun `nothing manufacturer is a nothing device`() {
        assertTrue(NothingDeviceRule.isNothingDevice("Nothing", "Nothing"))
    }

    @Test
    fun `brand alone is enough`() {
        assertTrue(NothingDeviceRule.isNothingDevice("unknown", "Nothing"))
    }

    @Test
    fun `manufacturer alone is enough`() {
        assertTrue(NothingDeviceRule.isNothingDevice("Nothing", "unknown"))
    }

    @Test
    fun `matching is case-insensitive and trims whitespace`() {
        assertTrue(NothingDeviceRule.isNothingDevice(" nothing ", "NOTHING"))
    }

    @Test
    fun `other oems are not nothing devices`() {
        assertFalse(NothingDeviceRule.isNothingDevice("Google", "google"))
        assertFalse(NothingDeviceRule.isNothingDevice("Samsung", "samsung"))
        assertFalse(NothingDeviceRule.isNothingDevice("Xiaomi", "Redmi"))
    }

    @Test
    fun `partial matches do not count`() {
        assertFalse(NothingDeviceRule.isNothingDevice("NothingElse", "NothingPhone"))
    }

    @Test
    fun `null or blank manufacturer and brand are not nothing devices`() {
        assertFalse(NothingDeviceRule.isNothingDevice(null, null))
        assertFalse(NothingDeviceRule.isNothingDevice("", "   "))
    }
}
