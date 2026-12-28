package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM normalization-matrix regression suite for call-screening number
 * handling, isolated to the `:screening-core` Gradle module.
 *
 * This is an extracted subset of the Cursor patch's
 * ScreeningNormalizationAndPrecedenceTest: normalization determinism, SIP/URI
 * digit-blob behavior, sentinel/shortcode key collisions, emergency-number
 * preservation and never-throws adversarial coverage. The precedence-rule
 * tests and the [ScreeningEvaluator] role/deadline gate test are intentionally
 * excluded from this extraction.
 *
 * Module provenance: this file references only `:screening-core` types in this
 * package plus JUnit4. It deliberately references NO `:data`, NO `:core-model`,
 * NO `:telecom-sim`, NO `app/` and NO `android.*` symbols, so it compiles and
 * runs on `:screening-core`'s isolated classpath (api `:feature-api` + JUnit).
 */
class ScreeningNormalizationMatrixTest {

    private fun call(
        number: String? = "+15551234567",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number, presentation, identity)

    private fun decide(
        number: String?,
        config: ScreeningConfig,
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ): ScreeningDecision = ScreeningRules.decide(call(number, presentation, identity), config)

    // --- Normalization: determinism and stable digit keys ---

    @Test
    fun normalize_keepsLeadingPlusOnlyWhenRawHasIt() {
        assertEquals("+15551234567", ScreeningRules.normalize("+15551234567"))
        assertEquals("+15551234567", ScreeningRules.normalize("  +1.555.123.4567 "))
        assertEquals("+15551234567", ScreeningRules.normalize("+1-555-123-4567"))
        // No leading '+' in the raw string -> no leading '+' in the key.
        assertEquals("15551234567", ScreeningRules.normalize("1 (555) 123-4567"))
        assertEquals("15551234567", ScreeningRules.normalize("tel:+15551234567"))
        // Local 10-digit forms collapse to 10 digits.
        assertEquals("5551234567", ScreeningRules.normalize("(555) 123-4567"))
        assertEquals("5551234567", ScreeningRules.normalize("555.123.4567"))
        // Documented gap: local 10-digit vs +E.164 11-digit are DIFFERENT keys.
        assertNotEquals(
            "local 10-digit and +E.164 11-digit currently normalize differently",
            ScreeningRules.normalize("(555) 123-4567"),
            ScreeningRules.normalize("+15551234567"),
        )
        // Deterministic across equivalent variants.
        val variants = listOf(
            "+15551234567",
            "+1 (555) 123-4567",
            "+1-555-123-4567",
            "  +1.555.123.4567 ",
            "1 (555) 123-4567",
        )
        assertEquals("+15551234567", ScreeningRules.normalize("+1 (555) 123-4567"))
        assertEquals("15551234567", ScreeningRules.normalize("1 (555) 123-4567"))
        for (variant in variants) {
            assertEquals("not deterministic for '$variant'", ScreeningRules.normalize(variant), ScreeningRules.normalize(variant))
        }
    }

    @Test
    fun normalize_nullBlankAndSentinelInputsAreSafeAndStable() {
        assertEquals("", ScreeningRules.normalize(null))
        assertEquals("", ScreeningRules.normalize(""))
        assertEquals("", ScreeningRules.normalize("   "))
        assertEquals("", ScreeningRules.normalize("+"))
        assertEquals("", ScreeningRules.normalize("++"))
        assertEquals("", ScreeningRules.normalize("-"))
        assertEquals("", ScreeningRules.normalize("abc"))
        // Signs are stripped, leaving bare digits (sentinels become "1"/"2"/"3").
        assertEquals("1", ScreeningRules.normalize("-1"))
        assertEquals("2", ScreeningRules.normalize("-2"))
        assertEquals("3", ScreeningRules.normalize("-3"))
        assertEquals("0", ScreeningRules.normalize("0"))
        assertEquals("000", ScreeningRules.normalize("000"))
        // No exceptions and deterministic across a broad adversarial list.
        val inputs = listOf<String?>(
            null, "", "   ", "+", "++", "-", "-1", "-2", "-3", "0", "000",
            "abc", "911", "112", "988", "000", "110", "01189998819991197253",
            "sip:1001@10.203.63.1", "sips:+15551234567@10.203.63.1",
            "SIP:Alice@Example.COM", "1001@pbx.local",
            "\u0000\u200B +1 555 123 4567 ", "tel:+15551234567",
        )
        val first = inputs.map { ScreeningRules.normalize(it) }
        val second = inputs.map { ScreeningRules.normalize(it) }
        assertEquals("normalize must be deterministic", first, second)
    }

    @Test
    fun normalize_sipUrisCollapseToDigitBlobsButNeverThrow() {
        // Observed: ScreeningRules.normalize extracts ALL digits, so SIP/URI
        // host/user digits merge into one blob and address identity is lost.
        assertEquals("100110203631", ScreeningRules.normalize("sip:1001@10.203.63.1"))
        assertEquals("1555123456710203631", ScreeningRules.normalize("sips:+15551234567@10.203.63.1"))
        assertEquals("155512345673", ScreeningRules.normalize("sips:+15551234567@toronto3.voip.ms;user=phone"))
        // A URI with no digits at all yields an empty key (not an exception,
        // and not a partial key).
        assertEquals("", ScreeningRules.normalize("SIP:Alice@Example.COM"))
        // Deterministic and non-throwing for each SIP/URI input.
        for (input in listOf(
            "sip:1001@10.203.63.1",
            "sips:+15551234567@toronto3.voip.ms;user=phone",
            "SIP:Alice@Example.COM",
            "1001@pbx.local",
        )) {
            val first = ScreeningRules.normalize(input)
            val second = ScreeningRules.normalize(input)
            assertEquals("not deterministic for '$input'", first, second)
            // Digit blobs are stable under a second normalization pass.
            assertEquals("not idempotent for '$input'", first, ScreeningRules.normalize(first))
        }
    }

    @Test
    fun sentinelsNeverMatchRealShortcodeRulesOnCallOrSmsPaths() {
        for (sentinel in listOf("1", "2", "3")) {
            val privateValue = "-$sentinel"
            assertEquals(sentinel, ScreeningRules.normalize(privateValue))

            // Android's negative identity sentinels do not identify the caller
            // represented by the same positive short code.
            assertEquals(
                "$privateValue must not match a call deny for $sentinel",
                ScreeningDecision.AllowRing,
                decide(privateValue, ScreeningConfig(enabled = true, explicitDeny = setOf(sentinel)), identity = CallerIdentity.Unsaved),
            )
            assertEquals(
                "$privateValue must not match an SMS deny for $sentinel",
                ScreeningDecision.AllowRing,
                ScreeningRules.decideSms(
                    IncomingSms(privateValue), SmsScreeningConfig(enabled = true, explicitDeny = setOf(sentinel)),
                ),
            )

            // The positive short code remains blockable on both real consumer paths.
            assertEquals(
                "$sentinel real call shortcode is denied",
                ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                decide(sentinel, ScreeningConfig(enabled = true, explicitDeny = setOf(sentinel)), identity = CallerIdentity.Unsaved),
            )
            assertEquals(
                "$sentinel real SMS shortcode is denied",
                ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decideSms(
                    IncomingSms(sentinel), SmsScreeningConfig(enabled = true, explicitDeny = setOf(sentinel)),
                ),
            )

            for (other in listOf("1", "2", "3") - sentinel) {
                assertEquals(
                    "$privateValue must not match unrelated call deny $other",
                    ScreeningDecision.AllowRing,
                    decide(privateValue, ScreeningConfig(enabled = true, explicitDeny = setOf(other)), identity = CallerIdentity.Unsaved),
                )
                assertEquals(
                    "$privateValue must not match unrelated SMS deny $other",
                    ScreeningDecision.AllowRing,
                    ScreeningRules.decideSms(
                        IncomingSms(privateValue), SmsScreeningConfig(enabled = true, explicitDeny = setOf(other)),
                    ),
                )
                assertEquals(
                    "$sentinel real call shortcode must not match unrelated deny $other",
                    ScreeningDecision.AllowRing,
                    decide(sentinel, ScreeningConfig(enabled = true, explicitDeny = setOf(other)), identity = CallerIdentity.Unsaved),
                )
                assertEquals(
                    "$sentinel real SMS shortcode must not match unrelated deny $other",
                    ScreeningDecision.AllowRing,
                    ScreeningRules.decideSms(
                        IncomingSms(sentinel), SmsScreeningConfig(enabled = true, explicitDeny = setOf(other)),
                    ),
                )
            }
        }
    }

    @Test
    fun emergencyAndShortcodeNumbersSurviveNormalizationAndDecisionWithoutThrowing() {
        for (number in listOf("911", "112", "988", "999", "000", "110", "01189998819991197253")) {
            assertEquals("must preserve '$number'", number, ScreeningRules.normalize(number))
            val result = runCatching {
                decide(number, ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT)), identity = CallerIdentity.Unsaved)
            }
            assertTrue("decide must not throw for '$number': ${result.exceptionOrNull()}", result.isSuccess)
            assertNotNull("decision must not be null for '$number'", result.getOrNull())
        }
    }

    @Test
    fun decide_neverThrowsAndAlwaysReturnsADecisionForAdversarialInputs() {
        val configs = listOf(
            ScreeningConfig(enabled = true),
            ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT, CallRule.HIDDEN),
                foreignPrefixes = setOf("+", "(1)", "")),
            ScreeningConfig(
                enabled = true,
                explicitDeny = setOf("1", "-1", "+15551234567", "sip:1001@10.203.63.1"),
                explicitAllow = setOf("+15551234567", "sip:1001@10.203.63.1"),
            ),
            ScreeningConfig(enabled = false),
        )
        val numbers = listOf<String?>(
            null, "", " ", "+", "++", "-", "-1", "-2", "-3", "0", "000",
            "911", "112", "988", "01189998819991197253",
            "(555) 123-4567", "555.123.4567", "+1-555-123-4567", "1 (555) 123-4567",
            "sip:1001@10.203.63.1", "sips:+15551234567@10.203.63.1", "SIP:Alice@Example.COM",
            "1001@pbx.local", "abc", "tel:+15551234567",
            "\u0000\u200B +1 555 123 4567 ", "1".repeat(5000),
        )
        val presentations = listOf(
            CallerPresentation.ALLOWED,
            CallerPresentation.WITHHELD,
            CallerPresentation.UNKNOWN,
            CallerPresentation.UNAVAILABLE,
        )
        val identities = listOf(
            CallerIdentity.Unsaved,
            CallerIdentity.Saved("Alice"),
            CallerIdentity.ContactsUnavailable,
            CallerIdentity.LookupError,
        )
        var combinations = 0
        for (number in numbers) {
            for (presentation in presentations) {
                for (identity in identities) {
                    for (config in configs) {
                        val result = runCatching { ScreeningRules.decide(IncomingCall(number, presentation, identity), config) }
                        assertTrue(
                            "decide threw for number='$number' presentation=$presentation identity=$identity: ${result.exceptionOrNull()}",
                            result.isSuccess,
                        )
                        assertNotNull("decision must be non-null", result.getOrNull())
                        combinations++
                    }
                }
            }
        }
        assertEquals(
            "sanity: exercised combination count",
            numbers.size * presentations.size * identities.size * configs.size,
            combinations,
        )
    }
}
