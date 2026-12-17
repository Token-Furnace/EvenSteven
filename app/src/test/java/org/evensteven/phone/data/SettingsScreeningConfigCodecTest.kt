package org.evensteven.phone.data

import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsScreeningConfigCodecTest {

    @Test
    fun `defaults on absent keys are fail-open and empty`() {
        val decoded = ScreeningConfigCodec.decode(emptyMap())

        assertFalse(decoded.enabled)
        assertFalse(decoded.rejectUnknown)
        assertFalse(decoded.rejectWithheld)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
    }

    @Test
    fun `round trip encode then decode preserves flags and normalized lists`() {
        val config = ScreeningConfig(
            enabled = true,
            rejectUnknown = true,
            rejectWithheld = false,
            foreignPrefixes = setOf("+44", "  +49  ", "", "  "),
            explicitDeny = setOf(" +15551234567 ", "001234", "  ")
        )

        val encoded = ScreeningConfigCodec.encode(config)
        val decoded = ScreeningConfigCodec.decode(encoded)

        assertTrue(decoded.enabled)
        assertTrue(decoded.rejectUnknown)
        assertFalse(decoded.rejectWithheld)
        assertEquals(setOf("+44", "+49"), decoded.foreignPrefixes)
        assertEquals(setOf("+15551234567", "001234"), decoded.explicitDeny)
    }

    @Test
    fun `encode uses comma-joined trimmed form and drops blanks`() {
        val config = ScreeningConfig(
            enabled = false,
            rejectUnknown = false,
            rejectWithheld = true,
            foreignPrefixes = setOf(" +44 ", " ", "+49"),
            explicitDeny = setOf(" 123 ", "")
        )

        val encoded = ScreeningConfigCodec.encode(config)

        assertEquals(false, encoded[ScreeningConfigCodec.KEY_ENABLED])
        assertEquals(false, encoded[ScreeningConfigCodec.KEY_REJECT_UNKNOWN])
        assertEquals(true, encoded[ScreeningConfigCodec.KEY_REJECT_WITHHELD])
        // Set iteration order is preserved for linked/preserved sets from our encode;
        // accept either order by checking decoded form as well.
        val prefixes = (encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String)
            .split(",").filter { it.isNotEmpty() }.toSet()
        val denies = (encoded[ScreeningConfigCodec.KEY_EXPLICIT_DENY] as String)
            .split(",").filter { it.isNotEmpty() }.toSet()
        assertEquals(setOf("+44", "+49"), prefixes)
        assertEquals(setOf("123"), denies)
        // No blank segments survive in the raw encoded strings.
        assertFalse((encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String).contains(" ,"))
        assertFalse((encoded[ScreeningConfigCodec.KEY_EXPLICIT_DENY] as String).contains(" ,"))
    }

    @Test
    fun `wrong-type values fall back to defaults without cross-type coercion`() {
        val decoded = ScreeningConfigCodec.decode(
            mapOf(
                ScreeningConfigCodec.KEY_ENABLED to "true",
                ScreeningConfigCodec.KEY_REJECT_UNKNOWN to 1,
                ScreeningConfigCodec.KEY_REJECT_WITHHELD to "false",
                ScreeningConfigCodec.KEY_FOREIGN_PREFIXES to listOf("+44"),
                ScreeningConfigCodec.KEY_EXPLICIT_DENY to 42,
            )
        )

        assertFalse(decoded.enabled)
        assertFalse(decoded.rejectUnknown)
        assertFalse(decoded.rejectWithheld)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
    }

    @Test
    fun `enabled flags decode independently and empty list string yields empty set`() {
        val decoded = ScreeningConfigCodec.decode(
            mapOf(
                ScreeningConfigCodec.KEY_ENABLED to true,
                ScreeningConfigCodec.KEY_REJECT_UNKNOWN to false,
                ScreeningConfigCodec.KEY_REJECT_WITHHELD to true,
                ScreeningConfigCodec.KEY_FOREIGN_PREFIXES to "",
                ScreeningConfigCodec.KEY_EXPLICIT_DENY to "   ,  ,",
            )
        )

        assertTrue(decoded.enabled)
        assertFalse(decoded.rejectUnknown)
        assertTrue(decoded.rejectWithheld)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
    }
}
