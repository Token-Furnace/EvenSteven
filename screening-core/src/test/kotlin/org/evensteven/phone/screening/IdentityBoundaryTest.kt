package org.evensteven.phone.screening

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckNumbers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IdentityBoundaryTest {
    @Test fun localDenyPreventsRemoteLookupAndNewMatchesDoNotAuthorizeOne() {
        val caller = ScamCallCheckCaller("+34600000001", homeCountry = "ES")
        val config = ScreeningConfig(enabled = true, explicitDeny = setOf("600000001"))
        assertTrue(ScamCallCheckNumbers.locallyBlocked(caller, config))
        assertNull(ScamCallCheckNumbers.lookupDigits("600000001", "ES"))
        val bare = setOf("34600000001")
        assertFalse(ScreeningRules.isAllowed("+34600000001", config.copy(explicitAllow = bare), "ES"))
        assertTrue(ScamCallCheckNumbers.locallyBlocked(caller, config.copy(explicitDeny = bare)))
        assertEquals("34600000001", ScamCallCheckNumbers.lookupDigits("+34600000001", "ES"))
    }

    @Test fun neverReadAnAddressOrServiceCodeAsAPhone() {
        for (sentinel in listOf("-1", "-2", "-3")) {
            assertNull(CountryPhoneReader.phoneText(sentinel))
            assertFalse(RecentlyDialled.contains(listOf(sentinel), sentinel.removePrefix("-")))
        }
        for (raw in listOf("sip:600000001@example.org", "600000001@pbx", "private", "AB600000001",
            "600000001#1", "*600000001", "600+000001", "12345", "123456", "000600000001")) {
            assertNull(raw, CountryPhoneReader.internationalDigits(raw, "ES"))
        }
    }

    @Test fun exitsBelongToTheOriginAndDoNotEatDomesticPrefixes() {
        for ((iso, exits) in mapOf(
            "AU" to listOf("0011"), "JP" to listOf("010"), "IL" to listOf("00", "012", "013", "014", "018"),
            "KR" to listOf("001", "002", "008"), "SG" to listOf("001", "002", "008"),
            "HK" to listOf("001"), "KZ" to listOf("810"), "RU" to listOf("810"),
            "BR" to listOf("0021"), "US" to listOf("011")
        )) {
            for (exit in exits) {
                val raw = "$exit 44 7700 900123"
                assertTrue(raw, CountryPhoneReader.explicitInternational(raw, iso))
                assertEquals(raw, "447700900123", CountryPhoneReader.internationalDigits(raw, iso))
                assertEquals(raw, "GB", CallerCountry.of(raw, iso))
                assertEquals(raw, "447700900123", SpamListParser.internationalDigits(raw, CallerCountry.callingCode(iso)))
            }
        }
        assertEquals("821000000001", CountryPhoneReader.internationalDigits("010-0000-0001", "KR"))
        assertEquals("390612345678", CountryPhoneReader.internationalDigits("06 1234 5678", "IT"))
        assertEquals("77010000001", CountryPhoneReader.internationalDigits("8 701 000 0001", "KZ"))
        assertNull(CountryPhoneReader.internationalDigits("0011447700900123", null))
        assertNull(CountryPhoneReader.internationalDigits("0011447700900123", "US"))
    }

    @Test fun sameDigitsWithDifferentMeaningsDoNotOverrideCountry() {
        for ((a, b) in listOf("5500000001" to "+5500000001", "+5500000001" to "5500000001")) {
            val sms = IncomingSms(a, homeCountry = "MX")
            val config = SmsScreeningConfig(enabled = true, explicitDeny = setOf(b))
            assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decideSms(sms, config))
            assertFalse(RecentlyDialled.contains(listOf(b), a, "MX"))
            assertFalse(ScreeningRules.isAllowed(a, ScreeningConfig(enabled = true, explicitAllow = setOf(b)), "MX"))
        }
        assertFalse(ScreeningRules.isAllowed("2025550100", ScreeningConfig(enabled = true,
            explicitAllow = setOf("+12025550100")), "GB"))
        assertFalse(RecentlyDialled.contains(listOf("9001234"), "+4477009001234", "GB"))
    }

    @Test fun explicitKeysAreIdempotentAndDifferentPlansStaySeparate() {
        val regions = listOf("AE", "IL", "UA", "SE", "CH", "NL", "ZA")
        val raw = "0500000001"
        val keys = regions.map { iso ->
            val key = requireNotNull(CountryPhoneReader.internationalDigits(raw, iso)) { iso }
            for (other in regions) {
                assertEquals("$iso in $other", key, CountryPhoneReader.internationalDigits("+$key", other))
                val config = ScreeningConfig(enabled = true, explicitAllow = setOf(raw))
                val reverse = config.copy(explicitAllow = setOf("+$key"))
                assertEquals(iso == other, ScreeningRules.isAllowed("+$key", config, other))
                assertEquals(iso == other, ScreeningRules.isAllowed(raw, reverse, other))
            }
            key
        }
        assertEquals(regions.size, keys.distinct().size)
        assertNull(CountryPhoneReader.internationalDigits(raw, null))
        assertNull(CountryPhoneReader.internationalDigits(raw, "ZZ"))
    }
}
