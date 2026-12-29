package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #958 strict validation: valid-FOR-REGION shapes only (Steve 2026-12-22).
 * All numbers are synthetic made-up shapes; several use the 555 fiction
 * range. Expected counts pin the choice-popup numbers (valid/rejected/dup).
 */
class SpamListStrictValidationTest {

    private fun accepted(text: String, scope: Set<String>, home: String? = null): SpamListValidation.Accepted =
        SpamListParser.parseValidated(text, scope, home) as SpamListValidation.Accepted

    @Test fun usAndCaByAreaCode() {
        val ok = accepted("+12025550143\n+14165550143\n", setOf("US", "CA"))
        assertEquals(2, ok.validCount)
        assertEquals(0, ok.rejectedCount)
        assertEquals("US", CallerCountry.countryForInternationalDigits("12025550143"))
        assertEquals("CA", CallerCountry.countryForInternationalDigits("14165550143"))
    }

    @Test fun unknownAreaCodeRejectedNotGuessed() {
        // 999 is unassigned in the NANP metadata (table comment).
        val ok = accepted("+19995550143\n+12025550143\n", setOf("US", "CA"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun nanpShapeRejectsBadNpaAndExchange() {
        // Exchange starting with 1 invalid in real NANP even for a known area code.
        val ok = accepted("+12021550143\n+12025550143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun canadaNumberOutsideUsScopeRejected() {
        val ok = accepted("+14165550143\n+12025550143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun chileShape() {
        val ok = accepted("+56221234567\n", setOf("CL")) // metadata mobile example 221234567
        assertEquals(1, ok.validCount)
        val bad = accepted("+56112345678\n+56912345\n+56221234567\n", setOf("CL"))
        assertEquals(1, bad.validCount)
        assertEquals(2, bad.rejectedCount)
    }

    @Test fun chileInternetTelephonyNumbersAndRangesAreValid() {
        val ok = accepted("+56444210220\n+564433255.*\n+5644421022\n", setOf("CL"))
        assertEquals(2, ok.validCount)
        assertEquals(1, ok.rejectedCount) // one digit short
    }

    @Test fun colombiaShape() {
        val ok = accepted("+573001234567\n+576015551234\n", setOf("CO"))
        assertEquals(2, ok.validCount)
        val bad = accepted("+572001234567\n+57300123\n+573001234567\n", setOf("CO"))
        assertEquals(1, bad.validCount)
        assertEquals(2, bad.rejectedCount)
    }

    @Test fun paraguayShape() {
        val ok = accepted("+595981123456\n", setOf("PY"))
        assertEquals(1, ok.validCount)
        // 101234567 starts with 1 (impossible) and 98112 is too short.
        val bad = accepted("+595101234567\n+59598112\n+595981123456\n", setOf("PY"))
        assertEquals(1, bad.validCount)
        assertEquals(2, bad.rejectedCount)
    }

    @Test fun customNoScopeAcceptsOnlyVerifiableInternational() {
        // Bare national digits are rejected without a declared scope (no
        // guessing from the device); an explicit +57 mobile passes.
        val ok = accepted("3001234567\n+573001234567\n", emptySet())
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun garbageIsRejectedNotCoerced() {
        val ok = accepted("call-me-now\n+1 (202) 555-0143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun duplicatesCountedSeparatelyAndFormatsCollapse() {
        val ok = accepted("+12025550143\n202-555-0143\n+12025550143\n", setOf("US"), home = "1")
        assertEquals(1, ok.validCount)
        assertEquals(2, ok.duplicateCount)
        assertEquals(0, ok.rejectedCount)
    }

    @Test fun rangePrefixAloneNeverProvesValidity() {
        // Reviewer example: +56000* has a CL prefix but its fixed national
        // digits are invalid for every completion — rejected at range level.
        val ok = accepted("+56000*\n+56221234567\n", setOf("CL"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
        val nanp = accepted("+1202555*\n+1999555*\n", setOf("US"))
        assertEquals(1, nanp.validCount)
        assertEquals(1, nanp.rejectedCount)
    }

    @Test fun rangesRespectScopeAndShape() {
        val ok = accepted("+1202555*\n+1416555*\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
        assertTrue(ok.valid.contains("12025550143"))
    }

    @Test fun unsupportedCountryFailsClosed() {
        // A country with no plan is rejected (fail closed). All countries in
        // CallerCountry.all now have a generalDesc plan, so this exercises the
        // "no plan" branch with a synthetic unknown calling code that resolves
        // to no country.
        val ok = accepted("+9991234567\n+12025550143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun widenedCountriesAcceptPossibleShapes() {
        val rows = listOf(
            "+447400123456" to "GB",
            "+353850123456" to "IE",
            "+4915123456789" to "DE",
            "+33612345678" to "FR",
            "+36201234567" to "HU",
            "+393123456789" to "IT",
            "+390212345678" to "IT",
            "+34612345678" to "ES",
            "+61412345678" to "AU",
        )
        for ((number, iso) in rows) {
            val digits = number.drop(1)
            assertTrue(number, CallerCountry.isValidForCountry(digits, iso))
            assertTrue(number, !CallerCountry.isValidForCountry(digits, "US"))
            val ok = accepted("$number\n", setOf(iso))
            assertEquals(number, 1, ok.validCount)
        }
        val shortGb = accepted("+44740012345\n+447400123456\n", setOf("GB"))
        assertEquals(1, shortGb.validCount)
        assertEquals(1, shortGb.rejectedCount)
        val gbRange = accepted("+447400*\n+447400123456\n", setOf("GB"))
        assertEquals(2, gbRange.validCount)
    }

    @Test fun generalDescOnlyMatchesAcceptedForClCoPy() {
        // #958: CL/CO/PY admission uses the existing generalDesc pattern only
        // (impossible-shape rejection, not unassigned). These shapes match
        // generalDesc but not the stricter fixed/mobile type patterns.
        val co = accepted("+576000000000\n+573001234567\n", setOf("CO"))
        assertEquals(2, co.validCount)
        assertEquals(0, co.rejectedCount)
        val cl = accepted("+5612300123456\n+56221234567\n", setOf("CL"))
        assertEquals(2, cl.validCount)
        assertEquals(0, cl.rejectedCount)
        val py = accepted("+595612345\n+595981123456\n", setOf("PY"))
        assertEquals(2, py.validCount)
        assertEquals(0, py.rejectedCount)
        // CallerCountry.isValidForCountry remains unchanged (stricter).
        assertTrue(!CallerCountry.isValidForCountry("576000000000", "CO"))
        assertTrue(!CallerCountry.isValidForCountry("5612300123456", "CL"))
        assertTrue(!CallerCountry.isValidForCountry("595612345", "PY"))
    }

    @Test fun rangeNeedsWitnessCompletion() {
        val ok = accepted("+56221*\n+56000*\n+56221234567\n", setOf("CL"))
        assertEquals(2, ok.validCount) // witnessed range + full mobile number
        assertEquals(1, ok.rejectedCount) // +56000* has no valid completion
        // Too-short ranges are rejected by the legacy minimum-length rule
        // before any witness logic runs.
        val short = accepted("+569*\n+56221234567\n", setOf("CL"))
        assertEquals(1, short.validCount)
        assertEquals(1, short.rejectedCount)
    }

    @Test fun mostlyGarbageWithOneValidStillReturnsCounts() {
        // Choice-flow contract: any valid row returns Accepted with counts
        // (the legacy mostly-unreadable share guard lives only in parse()).
        val result = SpamListParser.parseValidated(
            "+12025550143\njunk-one\njunk-two\njunk-three\njunk-four\n",
            setOf("US"),
            null,
        ) as SpamListValidation.Accepted
        assertEquals(1, result.validCount)
        assertEquals(4, result.rejectedCount)
    }

    @Test fun zeroValidWholesaleFails() {
        val result = SpamListParser.parseValidated(
            "junk-one\njunk-two\n",
            setOf("US"),
            null,
        )
        assertEquals(
            SpamListValidation.Failed(SpamListProblem.MOSTLY_UNREADABLE),
            result,
        )
    }

    @Test fun tollFreeAcceptedOnlyWithSharedUsCanadaScope() {
        // Boss958 2026-12-22: valid full toll-free numbers only where the
        // list explicitly declares shared US+Canada coverage; never
        // attributed to a single country or counted as Canadian.
        assertEquals(null, CallerCountry.countryForInternationalDigits("18005550143"))
        val shared = accepted("+18005550143\n+12025550143\n", setOf("US", "CA"))
        assertEquals(2, shared.validCount)
        assertEquals(0, shared.rejectedCount)
        val usOnly = accepted("+18005550143\n+12025550143\n", setOf("US"))
        assertEquals(1, usOnly.validCount)
        assertEquals(1, usOnly.rejectedCount)
        val custom = accepted("+18005550143\n+573001234567\n", emptySet())
        assertEquals(1, custom.validCount)
        assertEquals(1, custom.rejectedCount)
        // Full-number-only decision: NO toll-free wildcards, and no oversized
        // (>11 digit) NANP prefixes slip through either gate.
        val ranges = accepted("+1800555*\n+1800*\n+180055501234*\n+120255501234*\n+1202555*\n", setOf("US", "CA"))
        assertEquals(1, ranges.validCount)
        assertEquals(4, ranges.rejectedCount)
    }

    @Test fun aListOfOnlyUnsupportedCountriesSaysSo() {
        fun problem(text: String, scope: Set<String> = emptySet()) =
            (SpamListParser.parseValidated(text, scope, "1") as SpamListValidation.Failed).problem
        // Ranges for countries outside VALIDATED_COUNTRIES have no range plan:
        // they are unsupported (not merely invalid). NZ/MX full numbers are now
        // validated by CountryPlans (generalDesc).
        val unsupported = "+6421*\n+5255*\n"
        assertEquals(SpamListProblem.UNSUPPORTED_COUNTRY, problem(unsupported))
        // A supported country outside the list's own scope is not "unsupported".
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("+12025550143\n", setOf("CO")))
        // Full numbers for countries with a plan are not "unsupported" even when
        // the row is rejected for other reasons (wrong scope / bad shape).
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("+18765551234\n", setOf("US", "CA")))
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("64211234567\n"))
    }

    @Test fun impossibleShapesRejectedForCoreCountries() {
        // US: invalid NPA/NXX shape (0/1 start) and too short.
        val us = accepted("+10225550143\n+12020000000\n+12025550143\n", setOf("US"))
        assertEquals(1, us.validCount)
        assertEquals(2, us.rejectedCount)
        // CA: area code not assigned to CA.
        val ca = accepted("+12025550143\n+14165550143\n", setOf("CA"))
        assertEquals(1, ca.validCount)
        assertEquals(1, ca.rejectedCount)
        // CL: impossible national prefix/length.
        val cl = accepted("+56012345678\n+56912345\n+56221234567\n", setOf("CL"))
        assertEquals(1, cl.validCount)
        assertEquals(2, cl.rejectedCount)
        // CO: impossible prefix.
        val co = accepted("+572001234567\n+57300123\n+573001234567\n", setOf("CO"))
        assertEquals(1, co.validCount)
        assertEquals(2, co.rejectedCount)
        // PY: impossible prefix/length.
        val py = accepted("+595101234567\n+59598112\n+595981123456\n", setOf("PY"))
        assertEquals(1, py.validCount)
        assertEquals(2, py.rejectedCount)
    }

    @Test fun possibleButUnassignedShapesAcceptedForClCoPy() {
        // Shapes that match generalDesc but are not in the stricter type
        // patterns must be accepted (impossible-only rule).
        val cl = accepted("+5612300123456\n", setOf("CL"))
        assertEquals(1, cl.validCount)
        assertEquals(0, cl.rejectedCount)
        val co = accepted("+576000000000\n", setOf("CO"))
        assertEquals(1, co.validCount)
        assertEquals(0, co.rejectedCount)
        val py = accepted("+595612345\n", setOf("PY"))
        assertEquals(1, py.validCount)
        assertEquals(0, py.rejectedCount)
    }

    @Test fun nzAndMxAcceptedWithAndWithoutDeclaredScope() {
        // NZ mobile (generalDesc allows 2xxxxxxxx) and MX (10 digits).
        val withScope = accepted("+64211234567\n+525512345678\n", setOf("NZ", "MX"))
        assertEquals(2, withScope.validCount)
        assertEquals(0, withScope.rejectedCount)
        val noScope = accepted("+64211234567\n+525512345678\n", emptySet())
        assertEquals(2, noScope.validCount)
        assertEquals(0, noScope.rejectedCount)
    }

    @Test fun nzAndMxWrongPrefixOrLengthRejected() {
        // Wrong national prefix/length even though total length is 8..15.
        val bad = accepted(
            "+6401234567\n+642112345\n+52012345678\n+52551234567\n+64211234567\n+525512345678\n",
            setOf("NZ", "MX"),
        )
        // +6401234567 (NZ national starts 0, not allowed by generalDesc) reject
        // +642112345 (too short) reject
        // +52012345678 (MX national starts 0) reject
        // +52551234567 (10 digits total, too short for MX) reject
        assertEquals(2, bad.validCount)
        assertEquals(4, bad.rejectedCount)
    }

    @Test fun kzAndCaribbeanTerritoryAccepted() {
        // KZ is calling code 7 (shares with RU); number must match KZ generalDesc.
        val kz = accepted("+77001234567\n", setOf("KZ"))
        assertEquals(1, kz.validCount)
        // One Caribbean +1 territory (Jamaica) - valid NANP-shaped number in JM range.
        val jm = accepted("+16582345678\n", setOf("JM"))
        assertEquals(1, jm.validCount)
        assertEquals(0, jm.rejectedCount)
        // Also acceptable without declared scope (international row).
        val jmNoScope = accepted("+16582345678\n", emptySet())
        assertEquals(1, jmNoScope.validCount)
    }

    @Test fun rowOutsideDeclaredScopeRejected() {
        val ok = accepted("+14165550143\n+12025550143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
        assertTrue(ok.valid.contains("12025550143"))
    }

    @Test fun unknownCallingCodeRejected() {
        val ok = accepted("+9991234567\n+12025550143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun everyCountryInCallerCountryAllHasAPlan() {
        val missing = CallerCountry.all.filterNot { CountryPlans.hasPlan(it) }
        assertEquals("missing plans for: $missing", emptyList<String>(), missing)
        // Spot check: a plan exists and gives a calling code.
        assertEquals("64", CountryPlans.callingCode("NZ"))
        assertEquals("52", CountryPlans.callingCode("MX"))
        assertEquals("7", CountryPlans.callingCode("KZ"))
        assertEquals("1", CountryPlans.callingCode("JM"))
    }

    @Test fun isValidForCountryUnchanged() {
        // CallerCountry.isValidForCountry is left unchanged (US/CA strict type
        // patterns; CL/CO/PY type+general; others generalDesc/type as before).
        assertTrue(CallerCountry.isValidForCountry("12025550143", "US"))
        assertTrue(!CallerCountry.isValidForCountry("19995550143", "US"))
        assertTrue(CallerCountry.isValidForCountry("56221234567", "CL"))
        // CL generalDesc-only number is still rejected by CallerCountry.isValidForCountry
        // (unchanged stricter behavior) but accepted by list admission via CountryPlans.
        assertTrue(!CallerCountry.isValidForCountry("5612300123456", "CL"))
        assertTrue(CountryPlans.isValidForCountry("5612300123456", "CL"))
        assertTrue(CallerCountry.isValidForCountry("447400123456", "GB"))
        // Country outside VALIDATED_COUNTRIES remains false in CallerCountry (unchanged).
        assertTrue(!CallerCountry.isValidForCountry("64211234567", "NZ"))
        assertTrue(CountryPlans.isValidForCountry("64211234567", "NZ"))
    }

    @Test fun clCoPyRangeGeneralDescOnlyPrefixAcceptedImpossibleRejected() {
        // #958: CL/CO/PY range admission uses generalDesc-only witness (example
        // suffix completion), so a prefix possible under generalDesc but outside
        // the stricter type patterns is accepted.
        val cl = accepted("+56201*\n", setOf("CL"))
        assertEquals("CL generalDesc-only range", 1, cl.validCount)
        val co = accepted("+57600*\n", setOf("CO"))
        assertEquals("CO generalDesc-only range", 1, co.validCount)
        val py = accepted("+59520*\n", setOf("PY"))
        assertEquals("PY generalDesc-only range", 1, py.validCount)
        assertTrue(cl.valid.contains("56201234567"))  // CL: 201 + 221234567 suffix
        assertTrue(co.valid.contains("576002345678")) // CO: 600 + 6012345678 suffix
        assertTrue(py.valid.contains("595202345678")) // PY: 20 + 212345678 suffix

        // Impossible prefixes: no generalDesc completion exists.
        val bad = accepted("+56000*\n+57200*\n+59510*\n+56221234567\n", setOf("CL", "CO", "PY"))
        assertEquals(1, bad.validCount) // only the full CL number
        assertEquals(3, bad.rejectedCount)
        assertTrue(bad.valid.contains("56221234567"))
    }
}
