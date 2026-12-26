package org.evensteven.phone.data

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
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
                ScreeningConfigCodec.KEY_ENABLED to true,
                // Feed the SMS key to the call codec: it must NOT leak.
                SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN to true,
            )
        )

        assertEquals(true, smsOnly.rejectUnknown)
        assertEquals(setOf("TEST|silent_reject"), smsOnly.keywordRules)

        assertEquals(CallAction.OFF, callOnly.actions.actionFor(null, CallRule.NOT_CONTACT))  // SMS key didn't leak
    }

    @Test
    fun `key ownership sms keys are disjoint from call screening keys`() {
        val smsKeys = setOf(
            SmsScreeningConfigCodec.KEY_ENABLED,
            SmsScreeningConfigCodec.KEY_REJECT_UNKNOWN,
            SmsScreeningConfigCodec.KEY_REJECT_WITHHELD,
            SmsScreeningConfigCodec.KEY_FOREIGN_PREFIXES,
            SmsScreeningConfigCodec.KEY_EXPLICIT_DENY,
            SmsScreeningConfigCodec.KEY_EXPLICIT_ALLOW,
            SmsScreeningConfigCodec.KEY_KEYWORD_RULES,
        )
        val callKeys = setOf(
            ScreeningConfigCodec.KEY_ENABLED,
            ScreeningConfigCodec.KEY_REJECT_UNKNOWN,
            ScreeningConfigCodec.KEY_REJECT_WITHHELD,
            ScreeningConfigCodec.KEY_FOREIGN_PREFIXES,
            ScreeningConfigCodec.KEY_EXPLICIT_DENY,
            ScreeningConfigCodec.KEY_EXPLICIT_ALLOW,
        )
        assertEquals(7, smsKeys.size)
        assertEquals(6, callKeys.size)
        assertTrue("overlap=${smsKeys.intersect(callKeys)}", smsKeys.intersect(callKeys).isEmpty())
        assertTrue(smsKeys.none { it.startsWith("screening") })
        assertTrue(callKeys.none { it.startsWith("sms") })
    }

    @Test
    fun `sms encode delta leaves call screening entries untouched`() {
        // Simulation of the SMS SharedPreferences write path: encode only the
        // SMS codec keys into a backing map that already holds call screening.
        val backing = linkedMapOf<String, Any?>(
            ScreeningConfigCodec.KEY_ENABLED to true,
            ScreeningConfigCodec.KEY_EXPLICIT_DENY to "+15551234567",
        )
        val callBefore = backing.filterKeys { it.startsWith("screening_") }.toMap()

        val config = SmsScreeningConfig(
            enabled = true,
            rejectUnknown = true,
            rejectWithheld = true,
            foreignPrefixes = setOf("+44"),
            explicitDeny = setOf("+1555999"),
            explicitAllow = setOf("+442071234567"),
            keywordRules = setOf("BANK|silent_reject"),
        )
        val delta = SmsScreeningConfigCodec.encode(config)
        assertTrue(
            "encode must only write sms_screening_* keys",
            delta.keys.all { it.startsWith("sms_screening_") },
        )
        backing.putAll(delta)

        assertEquals(callBefore, backing.filterKeys { it.startsWith("screening_") }.toMap())
        assertEquals(true, backing[ScreeningConfigCodec.KEY_ENABLED])
        assertEquals(setOf("BANK|silent_reject"), SmsScreeningConfigCodec.decode(backing).keywordRules)
    }

    @Test
    fun `call encode delta leaves sms screening entries untouched`() {
        val backing = linkedMapOf<String, Any?>(
            SmsScreeningConfigCodec.KEY_ENABLED to true,
            SmsScreeningConfigCodec.KEY_KEYWORD_RULES to "BANK|silent_reject",
        )
        val smsBefore = backing.filterKeys { it.startsWith("sms_screening_") }.toMap()

        val call = ScreeningConfig(
            enabled = true,
            actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.NOT_CONTACT, CallAction.REJECT),
            explicitDeny = setOf("+15551234567"),
        )
        backing.putAll(ScreeningConfigCodec.encode(call))

        assertEquals(smsBefore, backing.filterKeys { it.startsWith("sms_screening_") }.toMap())
        assertEquals(true, backing[SmsScreeningConfigCodec.KEY_ENABLED])
    }
}