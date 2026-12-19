package org.evensteven.phone.data

import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.SmsScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsScreeningConfigCodecTest {

    @Test
    fun `defaults on absent keys are fail-open and empty`() {
        val decoded = SmsScreeningConfigCodec.decode(emptyMap())

        assertFalse(decoded.enabled)
        assertFalse(decoded.rejectUnknown)
        assertFalse(decoded.rejectWithheld)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.explicitAllow)
        assertEquals(emptySet<String>(), decoded.keywordRules)
    }

    @Test
    fun `round trip encode then decode preserves flags and normalized lists`() {
        val config = SmsScreeningConfig(
            enabled = true,
            rejectUnknown = true,
            rejectWithheld = false,
            foreignPrefixes = setOf("+44", "  +49  "),
            explicitDeny = setOf(" +15551234567 ", "001234"),
            explicitAllow = setOf(" +442071234567 "),
            keywordRules = setOf("FRAGMENT|silent_reject", "BANK|reject_to_folder")
        )

        val encoded = SmsScreeningConfigCodec.encode(config)
        val decoded = SmsScreeningConfigCodec.decode(encoded)

        assertTrue(decoded.enabled)
        assertTrue(decoded.rejectUnknown)
        assertFalse(decoded.rejectWithheld)
        assertEquals(setOf("+44", "+49"), decoded.foreignPrefixes)
        assertEquals(setOf("+15551234567", "001234"), decoded.explicitDeny)
        assertEquals(setOf("+442071234567"), decoded.explicitAllow)
        assertEquals(setOf("FRAGMENT|silent_reject", "BANK|reject_to_folder"), decoded.keywordRules)
    }

    @Test
    fun `wrong-type values fall back to defaults`() {
        val decoded = SmsScreeningConfigCodec.decode(
            mapOf(
                SmsScreeningConfigCodec.KEY_ENABLED to "true",
                SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN to 1,
                SmsScreeningConfigCodec.KEY_REJECT_WITHHELD to "false",
                SmsScreeningConfigCodec.KEY_FOREIGN_PREFIXES to listOf("+44"),
                SmsScreeningConfigCodec.KEY_EXPLICIT_DENY to 42,
                SmsScreeningConfigCodec.KEY_KEYWORD_RULES to 42,
            )
        )

        assertFalse(decoded.enabled)
        assertFalse(decoded.rejectUnknown)
        assertFalse(decoded.rejectWithheld)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.keywordRules)
    }

    @Test
    fun `enabled flags decode independently and empty list string yields empty set`() {
        val decoded = SmsScreeningConfigCodec.decode(
            mapOf(
                SmsScreeningConfigCodec.KEY_ENABLED to true,
                SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN to false,
                SmsScreeningConfigCodec.KEY_REJECT_WITHHELD to true,
                SmsScreeningConfigCodec.KEY_FOREIGN_PREFIXES to "",
                SmsScreeningConfigCodec.KEY_EXPLICIT_DENY to "   ,  ,",
                SmsScreeningConfigCodec.KEY_EXPLICIT_ALLOW to "",
                SmsScreeningConfigCodec.KEY_KEYWORD_RULES to "",
            )
        )

        assertTrue(decoded.enabled)
        assertFalse(decoded.rejectUnknown)
        assertTrue(decoded.rejectWithheld)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.explicitAllow)
        assertEquals(emptySet<String>(), decoded.keywordRules)
    }

    @Test
    fun `keyword rules preserve pipe delimiter`() {
        val config = SmsScreeningConfig(
            keywordRules = setOf("FRAGMENT|silent_reject", "BANK|reject_to_folder", "OTP|allow")
        )

        val encoded = SmsScreeningConfigCodec.encode(config)
        val decoded = SmsScreeningConfigCodec.decode(encoded)

        assertEquals(config.keywordRules, decoded.keywordRules)
    }

    @Test
    fun `key isolation sms vs call screening`() {
        // Verify that sms_screening_* keys don't leak to call screening
        val smsOnly = SmsScreeningConfigCodec.decode(
            mapOf(
                SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN to true,
                SmsScreeningConfigCodec.KEY_KEYWORD_RULES to "TEST|silent_reject"
            )
        )
        val callOnly = ScreeningConfigCodec.decode(
            mapOf(
                // Feed the SMS key to the call codec: it must NOT leak.
                SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN to true,
            )
        )

        assertEquals(true, smsOnly.rejectUnknown)
        assertEquals(setOf("TEST|silent_reject"), smsOnly.keywordRules)

        assertEquals(false, callOnly.rejectUnknown)  // SMS key didn't leak
    }
}