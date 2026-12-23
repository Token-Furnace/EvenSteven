package org.evensteven.phone.data

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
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
        assertFalse(decoded.actions.actionFor(null, CallRule.NOT_CONTACT) == CallAction.REJECT)
        assertFalse(decoded.actions.actionFor(null, CallRule.HIDDEN) == CallAction.REJECT)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.explicitAllow)
    }

    @Test
    fun `round trip encode then decode preserves flags and normalized lists`() {
        val config = ScreeningConfig(
            enabled = true,
            actions = rejecting(CallRule.NOT_CONTACT),
            foreignPrefixes = setOf("+44", "  +49  ", "", "  "),
            explicitDeny = setOf(" +15551234567 ", "001234", "  "),
            explicitAllow = setOf(" +442071234567 ", "")
        )

        val encoded = ScreeningConfigCodec.encode(config)
        val decoded = ScreeningConfigCodec.decode(encoded)

        assertTrue(decoded.enabled)
        assertTrue(decoded.actions.actionFor(null, CallRule.NOT_CONTACT) == CallAction.REJECT)
        assertFalse(decoded.actions.actionFor(null, CallRule.HIDDEN) == CallAction.REJECT)
        assertEquals(setOf("+44", "+49"), decoded.foreignPrefixes)
        assertEquals(setOf("+15551234567", "001234"), decoded.explicitDeny)
        assertEquals(setOf("+442071234567"), decoded.explicitAllow)
    }

    @Test
    fun `legacy map without explicit allow key decodes empty allow`() {
        val decoded = ScreeningConfigCodec.decode(
            mapOf(
                ScreeningConfigCodec.KEY_ENABLED to true,
                ScreeningConfigCodec.KEY_EXPLICIT_DENY to "+15551234567",
            )
        )

        assertTrue(decoded.enabled)
        assertEquals(setOf("+15551234567"), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.explicitAllow)
    }

    @Test
    fun `encode uses comma-joined trimmed form and drops blanks`() {
        val config = ScreeningConfig(
            enabled = false,
            actions = rejecting(CallRule.HIDDEN),
            foreignPrefixes = setOf(" +44 ", " ", "+49"),
            explicitDeny = setOf(" 123 ", ""),
            explicitAllow = setOf(" 999 ", " ")
        )

        val encoded = ScreeningConfigCodec.encode(config)

        assertEquals(false, encoded[ScreeningConfigCodec.KEY_ENABLED])
        assertEquals(config.actions, ScreeningActions.decode(encoded[ScreeningConfigCodec.KEY_ACTIONS] as String))
        // Set iteration order is preserved for linked/preserved sets from our encode;
        // accept either order by checking decoded form as well.
        val prefixes = (encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String)
            .split(",").filter { it.isNotEmpty() }.toSet()
        val denies = (encoded[ScreeningConfigCodec.KEY_EXPLICIT_DENY] as String)
            .split(",").filter { it.isNotEmpty() }.toSet()
        assertEquals(setOf("+44", "+49"), prefixes)
        assertEquals(setOf("123"), denies)
        assertEquals(
            setOf("999"),
            (encoded[ScreeningConfigCodec.KEY_EXPLICIT_ALLOW] as String)
                .split(",").filter { it.isNotEmpty() }.toSet()
        )
        // No blank segments survive in the raw encoded strings.
        assertFalse((encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String).contains(" ,"))
        assertFalse((encoded[ScreeningConfigCodec.KEY_EXPLICIT_DENY] as String).contains(" ,"))
        assertFalse((encoded[ScreeningConfigCodec.KEY_EXPLICIT_ALLOW] as String).contains(" ,"))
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
                ScreeningConfigCodec.KEY_EXPLICIT_ALLOW to 42,
            )
        )

        assertFalse(decoded.enabled)
        assertFalse(decoded.actions.actionFor(null, CallRule.NOT_CONTACT) == CallAction.REJECT)
        assertFalse(decoded.actions.actionFor(null, CallRule.HIDDEN) == CallAction.REJECT)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.explicitAllow)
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
                ScreeningConfigCodec.KEY_EXPLICIT_ALLOW to "",
            )
        )

        assertTrue(decoded.enabled)
        assertFalse(decoded.actions.actionFor(null, CallRule.NOT_CONTACT) == CallAction.REJECT)
        assertTrue(decoded.actions.actionFor(null, CallRule.HIDDEN) == CallAction.REJECT)
        assertEquals(emptySet<String>(), decoded.foreignPrefixes)
        assertEquals(emptySet<String>(), decoded.explicitDeny)
        assertEquals(emptySet<String>(), decoded.explicitAllow)
    }

    /** All settings keys owned by [ScreeningConfigCodec]. */
    private fun screeningKeys(): Set<String> = setOf(
        ScreeningConfigCodec.KEY_ENABLED,
        ScreeningConfigCodec.KEY_ACTIONS,
        ScreeningConfigCodec.KEY_REJECT_UNKNOWN,
        ScreeningConfigCodec.KEY_REJECT_WITHHELD,
        ScreeningConfigCodec.KEY_FOREIGN_PREFIXES,
        ScreeningConfigCodec.KEY_EXPLICIT_DENY,
        ScreeningConfigCodec.KEY_EXPLICIT_ALLOW,
        ScreeningConfigCodec.KEY_ALLOWED_COUNTRIES,
        ScreeningConfigCodec.KEY_REJECT_SCAM_CODES,
        ScreeningConfigCodec.KEY_SCAM_CODE_EXCEPTIONS,
    )

    /**
     * The SMS/messaging preference keys this app persists. Enumerated from the
     * production constants: [SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY]
     * is the only `sms_` settings key (grep of SettingsRepository/
     * SettingsSnapshotMapper), and [SettingsValueEncoder] re-exports the same
     * key. The sms-* modules keep no SharedPreferences keys of their own.
     */
    private fun messagingKeys(): Set<String> = setOf(
        SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY,
        SettingsValueEncoder.KEY_SMS_SAVED_SENDERS_ONLY,
    )

    @Test
    fun `screening keys are disjoint from sms settings keys`() {
        assertEquals(
            "messaging key enumeration changed: update this pin deliberately",
            setOf("sms_saved_senders_only"),
            messagingKeys(),
        )
        assertEquals(10, screeningKeys().size)
        assertTrue(
            "overlap=${screeningKeys().intersect(messagingKeys())}",
            screeningKeys().intersect(messagingKeys()).isEmpty(),
        )
        // No screening key is even prefixed like a messaging key, and no
        // messaging key is prefixed like a screening key.
        assertTrue(screeningKeys().none { it.startsWith("sms") })
        assertTrue(messagingKeys().none { it.startsWith("screening") })
    }

    @Test
    fun `applying the screening encode delta leaves sms entries untouched`() {
        // Simulation of the SharedPreferences write path: encode only the
        // codec keys into a map that already holds messaging settings.
        val backing = linkedMapOf<String, Any?>(
            SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY to true,
        )
        val messagingBefore = backing
            .filterKeys { it in messagingKeys() }
            .toMap()

        val config = ScreeningConfig(
            enabled = true,
            actions = rejecting(CallRule.NOT_CONTACT, CallRule.HIDDEN),
            foreignPrefixes = setOf("+44"),
            explicitDeny = setOf("+15551234567"),
            explicitAllow = setOf("+442071234567"),
        )
        val delta = ScreeningConfigCodec.encode(config)
        assertTrue(
            "encode must only write screening keys",
            delta.keys.all { it in screeningKeys() },
        )
        backing.putAll(delta)

        // Messaging entries are byte-identical (same values, same types).
        assertEquals(
            messagingBefore,
            backing.filterKeys { it in messagingKeys() }.toMap(),
        )
        assertEquals(true, backing[SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY])

        // Screening decodes exactly what was encoded.
        assertEquals(config.enabled, ScreeningConfigCodec.decode(backing).enabled)
        assertEquals(config.actions, ScreeningConfigCodec.decode(backing).actions)
        assertEquals(config.actions, ScreeningConfigCodec.decode(backing).actions)
        assertEquals(config.foreignPrefixes, ScreeningConfigCodec.decode(backing).foreignPrefixes)
        assertEquals(config.explicitDeny, ScreeningConfigCodec.decode(backing).explicitDeny)
        assertEquals(config.explicitAllow, ScreeningConfigCodec.decode(backing).explicitAllow)
    }

    @Test
    fun `screening encode delta never writes sms screening keys`() {
        val config = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT))
        val delta = ScreeningConfigCodec.encode(config)
        assertTrue(
            "encode must only write screening_* keys",
            delta.keys.all { it.startsWith("screening_") },
        )
        assertTrue(delta.keys.none { it.startsWith("sms_") })

        // A backing map holding sms_screening_* entries (the separate
        // evensteven_sms_screening prefs namespace) is untouched by the
        // screening write path simulated here.
        val backing = linkedMapOf<String, Any?>(
            "sms_screening_enabled" to true,
            "sms_screening_keyword_rules" to "BANK|silent_reject",
        )
        val smsBefore = backing.filterKeys { it.startsWith("sms_screening_") }.toMap()
        backing.putAll(delta)
        assertEquals(smsBefore, backing.filterKeys { it.startsWith("sms_screening_") }.toMap())
        assertEquals(true, backing["sms_screening_enabled"])
    }
}

/** Refuses the callers of [rules] on every line; the other rules do nothing. */
private fun rejecting(vararg rules: CallRule) = ScreeningActions(
    mapOf(
        ScreeningActions.ALL_LINES to listOf(CallRule.HIDDEN, CallRule.NOT_CONTACT, CallRule.SCAM_CODE, CallRule.COUNTRY)
            .associateWith { if (it in rules) CallAction.REJECT else CallAction.OFF }
    )
)
