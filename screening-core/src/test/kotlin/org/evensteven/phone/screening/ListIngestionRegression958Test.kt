package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit958-24 regression pins for list ingestion validation (spamline
 * partition): wholesale-failure mapping, entry-count ceiling, Chile and
 * shared-+1 boundaries, toll-free scope edges, JSON/CSV ingestion shapes,
 * and persisted round-trip. Complements SpamListStrictValidationTest;
 * every number here is a synthetic made-up shape. Validation-before-install
 * surface only (no refresh-dialog lifecycle).
 */
class ListIngestionRegression958Test {

    private fun accepted(text: String, scope: Set<String>, home: String? = null): SpamListValidation.Accepted =
        SpamListParser.parseValidated(text, scope, home) as SpamListValidation.Accepted

    private fun failedProblem(text: String, scope: Set<String>, home: String? = null): SpamListProblem =
        (SpamListParser.parseValidated(text, scope, home) as SpamListValidation.Failed).problem

    // ---- wholesale failures (validated path) ----

    @Test fun emptyAndWhitespaceAreNoNumbers() {
        assertEquals(SpamListProblem.NO_NUMBERS, failedProblem("", setOf("US")))
        assertEquals(SpamListProblem.NO_NUMBERS, failedProblem("  \n\n ", setOf("US")))
        assertEquals(SpamListProblem.NO_NUMBERS, failedProblem("[]", setOf("US")))
    }

    @Test fun webPageRejectedValidated() {
        assertEquals(
            SpamListProblem.WEB_PAGE,
            failedProblem("<html><body>+12025550143</body></html>", setOf("US")),
        )
        assertEquals(
            SpamListProblem.WEB_PAGE,
            failedProblem("prefix notice\n<!DOCTYPE html>\n+12025550143\n", setOf("US")),
        )
    }

    @Test fun incompleteJsonRejectedValidatedAndLegacy() {
        assertEquals(
            SpamListProblem.INCOMPLETE,
            failedProblem("[\"+12025550143\"", setOf("US")),
        )
        assertEquals(
            SpamListParse.Failed(SpamListProblem.INCOMPLETE),
            SpamListParser.parse("{\"number\": \"+12025550143\"", "1"),
        )
    }

    // ---- entry-count ceiling ----

    @Test fun legacyParseTooManyEntries() {
        val text = buildString {
            for (i in 0..SpamListParser.MAX_ENTRIES) append("+44").append(10_000_000 + i).append('\n')
        }
        assertEquals(SpamListParse.Failed(SpamListProblem.TOO_MANY), SpamListParser.parse(text, null))
    }

    @Test fun validatedTooManyEntries() {
        // Synthetic CO mobiles: 57 + 30 + 8 sequential digits (10-digit national,
        // 30x100-305-mobile branch). 200001 unique entries must refuse wholesale.
        val text = buildString {
            for (i in 0..SpamListParser.MAX_ENTRIES) {
                append("+5730").append("%08d".format(i)).append('\n')
            }
        }
        assertEquals(SpamListProblem.TOO_MANY, failedProblem(text, setOf("CO")))
    }

    // ---- Chile boundaries ----

    @Test fun chileNationalLengthBoundaries() {
        // 9-digit national accepted (mobile branch 9712...), 8- and 10-digit rejected.
        val ok = accepted("+56971234567\n+56221234567\n", setOf("CL"))
        assertEquals(2, ok.validCount)
        assertEquals(0, ok.rejectedCount)
        val bad = accepted("+5622123456\n+562212345678\n+56971234567\n", setOf("CL"))
        assertEquals(1, bad.validCount)
        assertEquals(2, bad.rejectedCount)
    }

    @Test fun chileTrunkZeroNationalRejected() {
        val ok = accepted("+560221234567\n+56221234567\n", setOf("CL"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    @Test fun chileRangeWitnessBoundaries() {
        // Witnessed mobile prefix admitted; zero-national prefix has no completion.
        val ok = accepted("+5697123*\n+560*\n+56971234567\n", setOf("CL"))
        assertEquals(2, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    // ---- shared +1 / NANP territories ----

    @Test fun nanpTerritoryOutsideUsCaFailsClosed() {
        // BS (242) is in the plan tables but has no encoded type pattern:
        // a BS-only list is unsupported-country, never admitted by prefix.
        assertEquals(
            SpamListProblem.UNSUPPORTED_COUNTRY,
            failedProblem("+12425550143\n", setOf("BS")),
        )
        val mixed = accepted("+12425550143\n+12025550143\n", setOf("BS", "US"))
        assertEquals(1, mixed.validCount)
        assertEquals(1, mixed.rejectedCount)
        assertEquals("BS", CallerCountry.countryForInternationalDigits("12425550143"))
    }

    @Test fun tollFreeNeedsBothUsAndCaScope() {
        val caOnly = accepted("+18005550143\n+14165550143\n", setOf("CA"))
        assertEquals(1, caOnly.validCount)
        assertEquals(1, caOnly.rejectedCount)
        // Neither row is inside {CO}: toll-free needs US+CA, the US number is
        // outside scope - zero valid rows refuses wholesale, not UNSUPPORTED
        // (both rows resolve to validated/shared classes, not unsupported).
        assertEquals(
            SpamListProblem.MOSTLY_UNREADABLE,
            failedProblem("+18665550143\n+12025550143\n", setOf("CO")),
        )
    }

    // ---- JSON / CSV ingestion shapes ----

    @Test fun jsonShapesAccepted() {
        val array = accepted("[\"+12025550143\", \"+14165550143\",]", setOf("US", "CA"))
        assertEquals(2, array.validCount)
        val objects = accepted(
            """[{"number":"+12025550143"},{"phone_number":14165550143}]""",
            setOf("US", "CA"),
        )
        assertEquals(2, objects.validCount)
    }

    @Test fun csvHeaderColumnAndQuoting() {
        val headed = accepted("carrier,number,note\nx,+12025550143,ok\ny,+14165550143,ok\n", setOf("US", "CA"))
        assertEquals(2, headed.validCount)
        assertEquals(0, headed.rejectedCount)
        val quoted = accepted("note,number\n\"a,b\",+12025550143\n", setOf("US"))
        assertEquals(1, quoted.validCount)
        assertEquals(0, quoted.rejectedCount)
    }

    @Test fun overlongLineIsOneBadRowNotCrash() {
        val long = "x".repeat(10_001)
        val ok = accepted("+12025550143\n$long\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }

    // ---- duplicates / ranges semantics ----

    @Test fun duplicateRangeFormats() {
        val ok = accepted("+1202555*\n+1202555*\n1202555*\n+12025550143\n", setOf("US"))
        assertEquals(2, ok.validCount) // range + contained full number are distinct entries
        assertEquals(1, ok.duplicateCount)
        assertEquals(1, ok.rejectedCount) // range without '+' rejected
    }

    @Test fun rangeAndContainedNumberCoverageCountsBoth() {
        val ok = accepted("+1202555*\n+12025550143\n", setOf("US"))
        assertEquals(2, ok.validCount)
        // Range prefix 1202555 (7 digits) over 11-digit NANP covers 10^4 numbers.
        assertEquals(10_001L, ok.valid.coveredCount)
        assertTrue(ok.valid.contains("12025550143"))
        assertTrue(ok.valid.contains("12025559999"))
    }

    // ---- persisted round-trip ----

    @Test fun persistedTextRoundTripsThroughValidatedParse() {
        val first = accepted("+1202555*\n+14165550143\n+56971234567\n", setOf("US", "CA", "CL"))
        assertEquals(3, first.validCount)
        val second = accepted(first.valid.toText(), setOf("US", "CA", "CL"))
        assertEquals(3, second.validCount)
        assertEquals(0, second.rejectedCount)
        assertEquals(0, second.duplicateCount)
        assertEquals(first.valid.coveredCount, second.valid.coveredCount)
        assertTrue(second.valid.contains("12025550143"))
        assertTrue(second.valid.contains("56971234567"))
    }

    @Test fun persistedTextRoundTripsThroughLegacyParse() {
        val first = accepted("+1202555*\n+12025550143\n", setOf("US"))
        val legacy = SpamListParser.parse(first.valid.toText(), "1") as SpamListParse.Ok
        assertTrue(legacy.list.contains("12025559999"))
        assertTrue(legacy.list.contains("12025550143"))
        assertEquals(first.valid.coveredCount, legacy.list.coveredCount)
    }

    // ---- explicit-international forms in validated path ----

    @Test fun doubleZeroPrefixValidated() {
        val ok = accepted("0012025550143\n+12025550143\n", setOf("US"))
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.duplicateCount)
        assertEquals(0, ok.rejectedCount)
    }

    @Test fun emptyScopeRejectsUnsupportedExplicitRows() {
        val ok = accepted("+442079460958\n+12025550143\n", emptySet())
        assertEquals(1, ok.validCount)
        assertEquals(1, ok.rejectedCount)
    }
}
