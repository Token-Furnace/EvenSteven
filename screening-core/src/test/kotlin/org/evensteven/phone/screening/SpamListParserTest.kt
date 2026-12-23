package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpamListParserTest {
    private fun list(text: String, code: String? = "1") = (SpamListParser.parse(text, code) as SpamListParse.Ok).list
    private fun problem(text: String) = (SpamListParser.parse(text, "1") as SpamListParse.Failed).problem

    @Test fun plainTextWithComments() {
        val l = list("# title\n+12025550143\n(202) 555-0144\n\n// note\n+442079460000\n")
        assertEquals(3, l.size)
        listOf("12025550143", "12025550144", "442079460000").forEach { assertTrue(it, l.contains(it)) }
        assertFalse(l.contains("12025550145"))
    }

    @Test fun csvUsesTheNamedColumnAndRanges() {
        val l = list("name,number,severity\n\"Doe, J\",+12025550143,2\nx,+33162*,1\n")
        assertTrue(l.contains("12025550143"))
        assertTrue(l.contains("33162123456"))
        assertFalse(l.contains("33163123456"))
    }

    @Test fun jsonObjectsAndArrays() {
        assertEquals(1, list("""{"updated":20261010,"numbers":[{"number":"+12025550143","reports":12345678}]}""").size)
        assertEquals(2, list("""["+12025550143", 12025550144]""").size)
        assertEquals(1, list("""{"day":20261010,"items":["+12025550143"]}""").size)
    }

    @Test fun rangesThatWouldCoverACountryOrAreaCodeAreIgnored() {
        assertEquals(SpamListProblem.NO_NUMBERS, problem("+1*\n+1902*\n+44*\n*\n"))
    }

    @Test fun nationalNumbersAreNotGuessedAbroad() {
        assertEquals(null, SpamListParser.internationalDigits("5321234567", countryCode = null))
        assertEquals("15322234567", SpamListParser.internationalDigits("5322234567", countryCode = "1"))
        assertEquals("573105551234", SpamListParser.internationalDigits("3105551234", countryCode = "57"))
        assertEquals(null, SpamListParser.internationalDigits("911", countryCode = "1"))
    }

    @Test fun nationalCallerIdsUseTheSimCountry() {
        mapOf(
            "CL" to ("912345678" to "56912345678"),
            "TR" to ("05321234567" to "905321234567"),
            "CO" to ("3105551234" to "573105551234"),
            "PY" to ("0981123456" to "595981123456"),
            "CN" to ("13912345678" to "8613912345678"),
            "KZ" to ("7012345678" to "77012345678"),
            "CA" to ("5195550123" to "15195550123"),
        ).forEach { (country, numbers) ->
            val (national, international) = numbers
            val code = CallerCountry.callingCode(country)
            assertEquals(country, international, SpamListParser.internationalDigits(national, code))
        }
        assertEquals(null, CallerCountry.callingCode(null))
        assertEquals(null, CallerCountry.callingCode("ZZ"))
    }

    @Test fun damagedFilesAreRefused() {
        assertEquals(SpamListProblem.WEB_PAGE, problem("<!doctype html><p>+12025550143"))
        assertEquals(SpamListProblem.INCOMPLETE, problem("""["+12025550143","+1202"""))
        assertEquals(SpamListProblem.NO_NUMBERS, problem(""))
        assertEquals(SpamListProblem.MOSTLY_UNREADABLE, problem("+12025550143\nhello\nworld\n"))
    }

    @Test fun hugeLineOfSeparatorsIsOneUnreadableRow() {
        val commas = ",".repeat(5 * 1024 * 1024)
        assertEquals(SpamListProblem.NO_NUMBERS, problem(commas))
        val both = SpamListParser.parseValidated("$commas\n+12025550143\n", setOf("US"), "1")
        both as SpamListValidation.Accepted
        assertEquals(1, both.validCount)
        assertEquals(1, both.rejectedCount)
        // Columns past the limit are not read, those before it are.
        assertEquals(1, list("name,number\nx,+12025550143" + ",".repeat(5_000)).size)
    }

    @Test fun rangesCountTheNumbersBehindThem() {
        assertEquals(10_000L, list("+1202555*\n").coveredCount)
        assertEquals(10_000_000L, list("+57300*\n").coveredCount)
        assertEquals(1_000L, list("+56442102*\n").coveredCount)
        assertEquals(1L, list("+12025550143\n").coveredCount)
    }

    @Test fun storedCopyReadsBackTheSame() {
        val l = list("+12025550143\n+33162*\n")
        val again = list(l.toText(), code = null)
        assertEquals(l.toText(), again.toText())
    }
}
