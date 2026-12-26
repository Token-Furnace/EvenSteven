package org.evensteven.phone.sip

import org.junit.Assert.*
import org.junit.Test

/**
 * Pins issue #47 F1: absent (first-run) selects the default, while a
 * present-but-invalid or unavailable value refuses — never defaults.
 * Normalization pinned here: trim, then uppercase, matched against the
 * enum name. Selection carries no raw stored value.
 */
class EngineSelectionTest {

    private val both = setOf(SipEngineKind.LINPHONE, SipEngineKind.BARESIP)
    private val linphoneOnly = setOf(SipEngineKind.LINPHONE)

    @Test
    fun absentWithDefaultSelectsDefault() {
        assertEquals(
            Selection.Selected(SipEngineKind.LINPHONE),
            EngineSelection.resolve(
                rawPresent = false, raw = null,
                available = both, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun absentWithoutDefaultIsUnavailable() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = false, raw = null,
                available = linphoneOnly, absentDefault = null,
            )
        )
    }

    @Test
    fun absentDefaultNotInAvailableSetIsUnavailable() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = false, raw = null,
                available = emptySet(), absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun presentLinphoneAvailableIsSelected() {
        assertEquals(
            Selection.Selected(SipEngineKind.LINPHONE),
            EngineSelection.resolve(
                rawPresent = true, raw = "LINPHONE",
                available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun presentValueIsTrimmedAndCaseInsensitive() {
        for (raw in listOf("linphone", "Linphone ", "  LINPHONE  ")) {
            assertEquals(
                "'$raw' must normalize to LINPHONE",
                Selection.Selected(SipEngineKind.LINPHONE),
                EngineSelection.resolve(
                    rawPresent = true, raw = raw,
                    available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
                )
            )
        }
    }

    @Test
    fun presentBaresipSelectedWhenAvailable() {
        assertEquals(
            Selection.Selected(SipEngineKind.BARESIP),
            EngineSelection.resolve(
                rawPresent = true, raw = "baresip",
                available = both, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun presentBlankIsUnavailableNeverDefault() {
        for (raw in listOf("", "   ")) {
            assertEquals(
                "blank must refuse, not take the absent default",
                Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE),
                EngineSelection.resolve(
                    rawPresent = true, raw = raw,
                    available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
                )
            )
        }
    }

    @Test
    fun presentNullRawIsUnavailableNeverDefault() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE),
            EngineSelection.resolve(
                rawPresent = true, raw = null,
                available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun unknownValueIsUnavailableAndNeverDefaults() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE),
            EngineSelection.resolve(
                rawPresent = true, raw = "baresip2",
                available = both, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun knownButUnavailableIsNotAvailable() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = true, raw = "BARESIP",
                available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun emptyAvailableSetRefusesKnownKind() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = true, raw = "LINPHONE",
                available = emptySet(), absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun logTokenIsLowercaseKindName() {
        assertEquals("linphone", EngineSelection.logToken(SipEngineKind.LINPHONE))
        assertEquals("baresip", EngineSelection.logToken(SipEngineKind.BARESIP))
    }

    // --- EngineChoiceParser matrix (issue #47 slice B) ---------------------
    // Pins the persisted-token parsing contract. Token set is derived from
    // SipEngineKind enum names (byte-identical to the serialization matched by
    // EngineSelection.resolve before extraction): trim + uppercase + enum name.
    // Current code is case-insensitive; this matrix pins that tolerance.

    @Test
    fun parserRoundTripsEachValidToken() {
        // Canonical persisted tokens (enum names) round-trip.
        assertEquals(SipEngineKind.LINPHONE, EngineChoiceParser.parse("LINPHONE"))
        assertEquals(SipEngineKind.BARESIP, EngineChoiceParser.parse("BARESIP"))
    }

    @Test
    fun parserAcceptsTrimmedAndCaseVariantTokensMatchingCurrentBehavior() {
        // Current parsing is case-insensitive and trims; pin that tolerance.
        val linphoneVariants = listOf("linphone", "Linphone", " LINPHONE ", "  linphone  ", "\tLINPHONE\n")
        for (raw in linphoneVariants) {
            assertEquals("linphone variant '$raw'", SipEngineKind.LINPHONE, EngineChoiceParser.parse(raw))
        }
        val baresipVariants = listOf("baresip", "Baresip", " BAREsIP ")
        for (raw in baresipVariants) {
            assertEquals("baresip variant '$raw'", SipEngineKind.BARESIP, EngineChoiceParser.parse(raw))
        }
    }

    @Test
    fun parserReturnsNullForNullEmptyAndWhitespace() {
        assertNull(EngineChoiceParser.parse(null))
        assertNull(EngineChoiceParser.parse(""))
        assertNull(EngineChoiceParser.parse("   "))
        assertNull(EngineChoiceParser.parse("\n\t "))
    }

    @Test
    fun parserReturnsNullForUnknownGarbageAndNonMatchingTokens() {
        // Unknown/garbage/case-variant-like-but-not-enum-name tokens are refused.
        // (Case variants of valid names ARE accepted above; these are not valid names.)
        val garbage = listOf(
            "baresip2",
            "LINPHONE2",
            "unknown",
            "SIP",
            "none",
            "null",
            "LIN PHONE",
            "BARE-SIP",
            "linphonee",
            "b are sip",
        )
        for (raw in garbage) {
            assertNull("garbage '$raw' must parse as null", EngineChoiceParser.parse(raw))
        }
    }

    // --- decideSwitch matrix (issue #47) -----------------------------------
    // Category-only: no raw stored value in the result. Uses resolve() internally.

    @Test
    fun decideSwitchAbsentRawSameAsCurrentKeepsCurrent() {
        val bothCalls = listOf(false, true)
        for (active in bothCalls) {
            assertEquals(
                "absent raw resolves to default=current; active=$active",
                EngineSelection.EngineSwitchDecision.KEEP_CURRENT,
                EngineSelection.decideSwitch(
                    rawPresent = false,
                    raw = null,
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchAbsentRawDefaultUnavailableIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "absent raw with unavailable default; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = false,
                    raw = null,
                    available = emptySet(),
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchSameSelectedKeepsCurrent() {
        for (active in listOf(false, true)) {
            assertEquals(
                "selected == current; active=$active",
                EngineSelection.EngineSwitchDecision.KEEP_CURRENT,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "LINPHONE",
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchDifferentSelectedNoActiveCallSwitchesOnRestart() {
        assertEquals(
            EngineSelection.EngineSwitchDecision.SWITCH_ON_RESTART,
            EngineSelection.decideSwitch(
                rawPresent = true,
                raw = "BARESIP",
                available = both,
                absentDefault = SipEngineKind.LINPHONE,
                currentKind = SipEngineKind.LINPHONE,
                hasActiveOrPendingCall = false,
            )
        )
    }

    @Test
    fun decideSwitchDifferentSelectedWithActiveCallDefers() {
        assertEquals(
            EngineSelection.EngineSwitchDecision.DEFERRED_ACTIVE_CALL,
            EngineSelection.decideSwitch(
                rawPresent = true,
                raw = "BARESIP",
                available = both,
                absentDefault = SipEngineKind.LINPHONE,
                currentKind = SipEngineKind.LINPHONE,
                hasActiveOrPendingCall = true,
            )
        )
    }

    @Test
    fun decideSwitchUnavailableUnknownValueIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "unknown value must be unavailable; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "bogus",
                    available = both,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchUnavailableKnownButNotAvailableIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "known but unavailable; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "BARESIP",
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun fallbackKindAfterUnavailable_baresipSavedFallsBackOnlyToAvailableDefault() {
        // #1300: saved BARESIP + library not in this build -> bundled
        // default (Linphone), so the line registers instead of dying.
        assertEquals(
            SipEngineKind.LINPHONE,
            EngineSelection.fallbackKindAfterUnavailable(
                savedKind = SipEngineKind.BARESIP,
                available = setOf(SipEngineKind.LINPHONE),
                absentDefault = SipEngineKind.LINPHONE,
            )
        )
        // No fallback when the default itself is unavailable/absent.
        assertNull(
            EngineSelection.fallbackKindAfterUnavailable(
                savedKind = SipEngineKind.BARESIP,
                available = setOf(SipEngineKind.BARESIP),
                absentDefault = SipEngineKind.LINPHONE,
            )
        )
        assertNull(
            EngineSelection.fallbackKindAfterUnavailable(
                savedKind = SipEngineKind.BARESIP,
                available = setOf(SipEngineKind.LINPHONE),
                absentDefault = null,
            )
        )
        // Never for other saved kinds or an absent/garbage choice: the
        // #47 no-fallback handling stays for every other selection.
        assertNull(
            EngineSelection.fallbackKindAfterUnavailable(
                savedKind = SipEngineKind.LINPHONE,
                available = setOf(SipEngineKind.LINPHONE),
                absentDefault = SipEngineKind.LINPHONE,
            )
        )
        assertNull(
            EngineSelection.fallbackKindAfterUnavailable(
                savedKind = null,
                available = setOf(SipEngineKind.LINPHONE),
                absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun decideSwitchPresentBlankIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "present blank must be unavailable; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "   ",
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }
}
