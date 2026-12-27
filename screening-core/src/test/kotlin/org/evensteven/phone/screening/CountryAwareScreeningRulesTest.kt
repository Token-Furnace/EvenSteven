package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #1458: country-aware block/allow matching through the shared
 * [CountryPhoneReader]. Both directions (national entry <-> +CC caller and
 * +CC entry <-> national caller), deny wins, NANP regression, cross-country
 * negative, and ambiguous-without-region separation.
 */
class CountryAwareScreeningRulesTest {

    private val enabled = ScreeningConfig(enabled = true)
    private val contactsOnly = enabled.copy(actions = rejecting(CallRule.NOT_CONTACT))

    private fun call(
        number: String?,
        homeCountry: String?,
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = IncomingCall(number = number, identity = identity, homeCountry = homeCountry)

    private data class Case(val iso: String, val national: String, val international: String)

    // National form as a user would save it (trunk where applicable) and the
    // E.164 +CC form the network presents. These exercise the reader's trunk
    // rules (RU 8, IT keeps 0, others drop 0 / none).
    private val cases = listOf(
        Case("GB", "07400123456", "+447400123456"),
        Case("IE", "0851234567", "+353851234567"),
        Case("DE", "01512345678", "+491512345678"),
        Case("FR", "0612345678", "+33612345678"),
        Case("AU", "0412345678", "+61412345678"),
        Case("IN", "09876543210", "+919876543210"),
        Case("BR", "11987654321", "+5511987654321"),
        Case("CN", "13812345678", "+8613812345678"),
        Case("JP", "09012345678", "+819012345678"),
        Case("ZA", "0821234567", "+27821234567"),
        Case("NG", "08012345678", "+2348012345678"),
        Case("RU", "89161234567", "+79161234567"),
        Case("MX", "5512345678", "+525512345678"),
        Case("DK", "20123456", "+4520123456"),
        Case("US", "4155550123", "+14155550123"),
    )

    @Test
    fun nationalBlockEntry_matchesInternationalCaller_allCountries() {
        for (c in cases) {
            val cfg = enabled.copy(explicitDeny = setOf(c.national))
            assertEquals(
                "national deny should block +CC caller for ${c.iso}",
                ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decide(call(c.international, c.iso), cfg),
            )
        }
    }

    @Test
    fun internationalBlockEntry_matchesNationalCaller_allCountries() {
        for (c in cases) {
            val cfg = enabled.copy(explicitDeny = setOf(c.international))
            assertEquals(
                "international deny should block national caller for ${c.iso}",
                ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decide(call(c.national, c.iso), cfg),
            )
        }
    }

    @Test
    fun nationalAllowEntry_matchesInternationalCaller_allCountries() {
        for (c in cases) {
            val cfg = contactsOnly.copy(explicitAllow = setOf(c.national))
            assertEquals(
                "national allow should ring +CC caller for ${c.iso}",
                ScreeningDecision.AllowRing,
                ScreeningRules.decide(call(c.international, c.iso), cfg),
            )
        }
    }

    @Test
    fun internationalAllowEntry_matchesNationalCaller_allCountries() {
        for (c in cases) {
            val cfg = contactsOnly.copy(explicitAllow = setOf(c.international))
            assertEquals(
                "international allow should ring national caller for ${c.iso}",
                ScreeningDecision.AllowRing,
                ScreeningRules.decide(call(c.national, c.iso), cfg),
            )
        }
    }

    @Test
    fun denyWinsOverAllow_crossForm() {
        // Deny stored as national, allow as international, caller is international.
        val cfg = enabled.copy(
            explicitDeny = setOf("07400123456"),
            explicitAllow = setOf("+447400123456"),
        )
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call("+447400123456", "GB"), cfg),
        )
        // Reverse: deny international, allow national, caller national.
        val cfg2 = enabled.copy(
            explicitDeny = setOf("+447400123456"),
            explicitAllow = setOf("07400123456"),
        )
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call("07400123456", "GB"), cfg2),
        )
    }

    @Test
    fun nanpFoldRegression_canonicalNumber_and_match() {
        // Device-proven (#36): trunk presents 11-digit leading-1, block is 10-digit.
        assertEquals(
            ScreeningRules.canonicalNumber("5199144202"),
            ScreeningRules.canonicalNumber("15199144202"),
        )
        assertEquals(
            ScreeningRules.canonicalNumber("+15199144202"),
            ScreeningRules.canonicalNumber("5199144202"),
        )
        val denyNational = enabled.copy(explicitDeny = setOf("5199144202"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call("+15199144202", "US"), denyNational),
        )
        val denyIntl = enabled.copy(explicitDeny = setOf("+15199144202"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call("5199144202", "US"), denyIntl),
        )
        // Also works with no region (legacy behavior).
        val denyNoRegion = enabled.copy(explicitDeny = setOf("5199144202"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call("15199144202", null), denyNoRegion),
        )
    }

    @Test
    fun foreignCallerNeverFoldedOntoLocalEntry_crossCountryNegative() {
        // +33 (FR) caller must not match a GB national entry, even with GB home.
        val cfg = enabled.copy(explicitDeny = setOf("07123456789"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decide(call("+33612345678", "GB"), cfg),
        )
        // And a GB entry must not match a bare foreign-looking number.
        val cfg2 = contactsOnly.copy(explicitAllow = setOf("07400123456"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.UNKNOWN),
            ScreeningRules.decide(call("+33612345678", "GB"), cfg2),
        )
    }

    @Test
    fun ambiguousBareNumberWithoutRegion_staysSeparate() {
        // National GB entry vs +CC caller but NO region: cannot attribute the
        // national entry, so must NOT match (no cross-country fold/guess).
        val cfg = enabled.copy(explicitDeny = setOf("07400123456"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decide(call("+447400123456", null), cfg),
        )
        // Also allow direction.
        val allowCfg = contactsOnly.copy(explicitAllow = setOf("07400123456"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.UNKNOWN),
            ScreeningRules.decide(call("+447400123456", null), allowCfg),
        )
        // Two bare national numbers with no region but same digits still match
        // (same-string equality, not cross-country guessing).
        val sameBare = enabled.copy(explicitDeny = setOf("07400123456"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(call("07400123456", null), sameBare),
        )
    }
}
