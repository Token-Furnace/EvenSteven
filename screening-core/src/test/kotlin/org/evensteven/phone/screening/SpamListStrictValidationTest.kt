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
        val bad = accepted("+595201234567\n+595101234567\n+595981123456\n", setOf("PY"))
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

    @Test fun crossListOwnedEntriesAreDroppedAndCountedAsDuplicates() {
        val ok = SpamListParser.parseValidated(
            "+12025550143\n+12025550144\n+12025550144\n+1202555*\n",
            setOf("US"), null,
            alreadyInstalled = setOf("12025550143", "1202555*"),
        ) as SpamListValidation.Accepted
        assertEquals(1, ok.validCount)
        assertEquals(0, ok.rejectedCount)
        assertEquals(3, ok.duplicateCount) // owned + repeated + owned range
        assertEquals(setOf("12025550144"), ok.valid.entries())
        // All rows owned elsewhere: accepted as an empty snapshot, not refused.
        val all = SpamListParser.parseValidated(
            "+12025550143\n", setOf("US"), null, alreadyInstalled = setOf("12025550143"),
        ) as SpamListValidation.Accepted
        assertEquals(0, all.validCount)
        assertEquals(0, all.rejectedCount)
        assertEquals(1, all.duplicateCount)
        assertTrue(all.valid.entries().isEmpty())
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
        // NZ (+64) has no encoded national-shape pattern: unverifiable rows
        // are dropped, never admitted on prefix+length alone.
        val ok = accepted("+64211234567\n+12025550143\n", setOf("NZ", "US"))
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

    @Test fun generalDescOnlyMatchesAreRejectedByTypePatterns() {
        // CO 6000000000 matches generalDesc (60xx + 6) but no fixed/mobile type.
        val co = accepted("+576000000000\n+573001234567\n", setOf("CO"))
        assertEquals(1, co.validCount)
        assertEquals(1, co.rejectedCount)
        // CL 12300-branch exists only in generalDesc, no fixed/mobile type.
        val cl = accepted("+5612300123456\n+56221234567\n", setOf("CL"))
        assertEquals(1, cl.validCount)
        assertEquals(1, cl.rejectedCount)
        // PY 6-digit national starting 61: generalDesc-only length, no type.
        val py = accepted("+595612345\n+595981123456\n", setOf("PY"))
        assertEquals(1, py.validCount)
        assertEquals(1, py.rejectedCount)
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
        val unsupported = "+64211234567\n+525555555555\n+64*\n+52 55 5555 5555\n"
        assertEquals(SpamListProblem.UNSUPPORTED_COUNTRY, problem(unsupported))
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("+64211234567\nhello\n"))
        assertEquals(SpamListProblem.UNSUPPORTED_COUNTRY, problem("+18765551234\n", setOf("US", "CA")))
        // Anything else among the rows: the list is simply unusable.
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("+64211234567\nhello\n"))
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("64211234567\n"))
        // A supported country outside the list's own scope is not "unsupported".
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("+12025550143\n", setOf("CO")))
    }
}
