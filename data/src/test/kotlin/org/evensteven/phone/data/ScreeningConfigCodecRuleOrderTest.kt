package org.evensteven.phone.data

import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #34/#498 rule-order landing, codec slice: persistence round-trip
 * cases from the staged RuleOrderRegressionTest suite, moved to :data
 * because ScreeningConfigCodec lives here (screening-core tests cannot
 * see :data). Rule-order/decide cases stay in
 * screening-core RuleOrderRegressionTest.
 */
class ScreeningConfigCodecRuleOrderTest {


    @Test
    fun codecRoundTripPreservesFlagsAndSets() {
        val cfg = ScreeningConfig(
            enabled = true,
            rejectUnknown = true,
            rejectWithheld = false,
            foreignPrefixes = setOf("+44", "+49"),
            explicitDeny = setOf("+1555"),
            explicitAllow = setOf("+1666"),
        )
        val decoded = ScreeningConfigCodec.decode(ScreeningConfigCodec.encode(cfg))
        assertEquals(cfg.enabled, decoded.enabled)
        assertEquals(cfg.rejectUnknown, decoded.rejectUnknown)
        assertEquals(cfg.rejectWithheld, decoded.rejectWithheld)
        assertEquals(cfg.foreignPrefixes, decoded.foreignPrefixes)
        assertEquals(cfg.explicitDeny, decoded.explicitDeny)
        assertEquals(cfg.explicitAllow, decoded.explicitAllow)
    }

    @Test
    fun codecDefaultsAreFailOpenOnEmptyOrMissingMap() {
        val d = ScreeningConfigCodec.decode(emptyMap())
        assertFalse(d.enabled)
        assertFalse(d.rejectUnknown)
        assertFalse(d.rejectWithheld)
        assertTrue(d.foreignPrefixes.isEmpty())
        assertTrue(d.explicitDeny.isEmpty())
        assertTrue(d.explicitAllow.isEmpty())
    }

    @Test
    fun codecMalformedWrongTypeValuesFailSafeToDefaults() {
        val d = ScreeningConfigCodec.decode(mapOf(
            ScreeningConfigCodec.KEY_ENABLED to "true",
            ScreeningConfigCodec.KEY_REJECT_UNKNOWN to 1,
            ScreeningConfigCodec.KEY_REJECT_WITHHELD to listOf(true),
            ScreeningConfigCodec.KEY_FOREIGN_PREFIXES to 42,
            ScreeningConfigCodec.KEY_EXPLICIT_DENY to false,
            ScreeningConfigCodec.KEY_EXPLICIT_ALLOW to mapOf("x" to "y"),
        ))
        assertEquals(ScreeningConfig(), d)
    }

    @Test
    fun codecNormalizationTrimsDropsBlanksAndDedupes() {
        val d = ScreeningConfigCodec.decode(mapOf(
            ScreeningConfigCodec.KEY_ENABLED to true,
            ScreeningConfigCodec.KEY_FOREIGN_PREFIXES to " +44 , , +44 , +49 ,  ",
            ScreeningConfigCodec.KEY_EXPLICIT_DENY to "  +1555  ,+1555,,",
            ScreeningConfigCodec.KEY_EXPLICIT_ALLOW to " , +1666 , ",
        ))
        assertEquals(setOf("+44", "+49"), d.foreignPrefixes)
        assertEquals(setOf("+1555"), d.explicitDeny)
        assertEquals(setOf("+1666"), d.explicitAllow)
    }

    @Test
    fun codecLegacyMapWithoutAllowKeyDecodesEmptyAllow() {
        val d = ScreeningConfigCodec.decode(mapOf(
            ScreeningConfigCodec.KEY_ENABLED to true,
            ScreeningConfigCodec.KEY_EXPLICIT_DENY to "+1555",
            // no KEY_EXPLICIT_ALLOW
        ))
        assertTrue(d.enabled)
        assertEquals(setOf("+1555"), d.explicitDeny)
        assertTrue(d.explicitAllow.isEmpty())
    }

    @Test
    fun codecEncodeDropsBlankSegmentsAndIsRoundTrippable() {
        val encoded = ScreeningConfigCodec.encode(ScreeningConfig(
            enabled = true,
            foreignPrefixes = setOf(" +44 ", "", "  "),
            explicitDeny = setOf(" ", "+1"),
            explicitAllow = setOf(""),
        ))
        val d = ScreeningConfigCodec.decode(encoded)
        assertEquals(setOf("+44"), d.foreignPrefixes)
        assertEquals(setOf("+1"), d.explicitDeny)
        assertTrue(d.explicitAllow.isEmpty())
        // raw encoded strings should not contain blank segments
        val rawPrefixes = encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String
        assertFalse(rawPrefixes.contains(",,"))
        assertFalse(rawPrefixes.startsWith(","))
        assertFalse(rawPrefixes.endsWith(","))
    }

}
