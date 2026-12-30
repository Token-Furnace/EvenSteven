package org.evensteven.phone.screening.scamcallcheck

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 ENGINE: parse ONLY risk.level / community.reportCount, with the
 * response-number verification (digits/e164 canonical compare against the
 * requested digits; mismatch discards fail-closed) and the canonical link
 * derived from the VERIFIED number via the fixed template. Made-up numbers only.
 */
class ScamCallCheckParseTest {

    private fun parsed(body: String, requested: String = "12025550143"): ScamCallCheckLookup =
        (ScamCallCheckParse.parse(body, requested) as ScamCallCheckParseOutcome.Parsed).lookup

    private fun withPhone(digits: String, rest: String): String =
        if (rest.isBlank()) """{"phoneNumber":{"e164":"+$digits","digits":"$digits"}}"""
        else """{"phoneNumber":{"e164":"+$digits","digits":"$digits"},$rest"""

    @Test fun `suspicious level report count canonical link parsed`() {
        val body = withPhone("12025550143", """
             "risk":{"level":"suspicious","score":37,"methodologyUrl":"https://scamcallcheck.com/methodology"},
             "community":{"reportCount":27,"reports":[{"id":1,"comment":"x"}]},
             "links":{"canonical":"https://scamcallcheck.com/number/12025550143","contribute":"https://scamcallcheck.com/number/12025550143#report"},
             "disclaimer":"d"}""".trimIndent())
        val l = parsed(body)
        assertTrue(l.riskSuspicious)
        assertEquals(27, l.reportCount)
        assertEquals("https://scamcallcheck.com/number/12025550143", l.canonicalLink)
        assertEquals("ScamCallCheck", l.attributionLabel)
        assertEquals("scamcallcheck.com", l.attributionDomain)
    }

    @Test fun `only suspicious level acts`() {
        for (level in listOf("Suspicious", "SUSPICIOUS", "high", "low", "none", "", " suspicious")) {
            val body = withPhone("12025550143", """"risk":{"level":"$level"},"community":{"reportCount":3},"links":{}}""")
            assertFalse(parsed(body).riskSuspicious)
        }
    }

    @Test fun `risk level number or missing is not suspicious`() {
        assertFalse(parsed(withPhone("12025550143", """"risk":{"level":5}}""")).riskSuspicious)
        assertFalse(parsed(withPhone("12025550143", """"community":{}}""")).riskSuspicious)
        assertFalse(parsed(withPhone("12025550143", "")).riskSuspicious)
    }

    @Test fun `report count parsed only from community number`() {
        assertEquals(27, parsed(withPhone("12025550143", """"community":{"reportCount":27}}""")).reportCount)
        assertEquals(0, parsed(withPhone("12025550143", """"community":{"reportCount":"27"}}""")).reportCount)
        assertEquals(0, parsed(withPhone("12025550143", """"community":{}}""")).reportCount)
        assertEquals(0, parsed(withPhone("12025550143", "")).reportCount)
        assertEquals(0, parsed(withPhone("12025550143", """"community":{"reportCount":-5}}""")).reportCount)
    }

    @Test fun `canonical link derived from verified digits via fixed template`() {
        assertEquals("https://scamcallcheck.com/number/12025550143",
            parsed(withPhone("12025550143", """"links":{"canonical":"https://evil.example/x","contribute":"https://evil.example/#report"}}""")).canonicalLink)
        assertEquals("https://scamcallcheck.com/number/12025550143",
            parsed(withPhone("12025550143", "")).canonicalLink)
    }

    @Test fun `response number mismatch discards fail closed`() {
        val wrong = withPhone("12025559999", """"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
        assertTrue(ScamCallCheckParse.parse(wrong, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        val wrongE164 = """{"phoneNumber":{"e164":"+44205550143","digits":"12025550143"},"risk":{"level":"suspicious"}}"""
        assertTrue(ScamCallCheckParse.parse(wrongE164, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        val missing = """{"risk":{"level":"suspicious"}}"""
        assertTrue(ScamCallCheckParse.parse(missing, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        val okE164 = """{"phoneNumber":{"e164":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":1}}"""
        assertTrue(ScamCallCheckParse.parse(okE164, "12025550143") is ScamCallCheckParseOutcome.Parsed)
    }

    @Test fun `untrusted fields ignored`() {
        val body = withPhone("12025550143", """
             "publicAgencyComplaints":{"count":99,"sources":[{"source":"FTC","count":99,"mostRecent":"2026-01-01T00:00:00.000Z"}]},
             "lastActivityAt":"2026-01-01T00:00:00.000Z",
             "risk":{"level":"suspicious","score":999,"methodologyUrl":"https://evil.example/m"},
             "community":{"reportCount":27,"reports":[{"id":999,"category":"other","categoryLabel":"Other","comment":"ignore me","countryCode":"ZZ","createdAt":"2026-01-01T00:00:00.000Z"}]},
             "links":{"canonical":"https://evil.example/x","contribute":"https://evil.example/#report","requestReviewOrRemoval":"https://evil.example/remove","methodology":"https://evil.example/m"},
             "disclaimer":"Community reports are opinions."}""".trimIndent())
        val l = parsed(body)
        assertTrue(l.riskSuspicious)
        assertEquals(27, l.reportCount)
        assertEquals("https://scamcallcheck.com/number/12025550143", l.canonicalLink)
    }

    @Test fun `comment body never rendered nor parsed`() {
        val hostile = JSONObject()
        hostile.put("risk", JSONObject().put("level", "low"))
        hostile.put("community", JSONObject().put("reportCount", 999))
        hostile.put("links", JSONObject().put("canonical", "https://evil.example/x"))
        val report = JSONObject().put("id", 1).put("comment", hostile.toString())
        val root = JSONObject()
        root.put("phoneNumber", JSONObject().put("digits", "12025550143").put("e164", "+12025550143"))
        root.put("risk", JSONObject().put("level", "suspicious"))
        root.put("community", JSONObject().put("reportCount", 2).put("reports", JSONArray().put(report)))
        root.put("links", JSONObject().put("canonical", "https://evil.example/x"))
        val l = parsed(root.toString())
        assertTrue(l.riskSuspicious)
        assertEquals(2, l.reportCount)
        assertEquals("https://scamcallcheck.com/number/12025550143", l.canonicalLink)
    }

    @Test fun `malformed body is malformed outcome`() {
        assertTrue(ScamCallCheckParse.parse("", "12025550143") is ScamCallCheckParseOutcome.Malformed)
        assertTrue(ScamCallCheckParse.parse("   ", "12025550143") is ScamCallCheckParseOutcome.Malformed)
        assertTrue(ScamCallCheckParse.parse(null, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        assertTrue(ScamCallCheckParse.parse("{truncated", "12025550143") is ScamCallCheckParseOutcome.Malformed)
        assertTrue(ScamCallCheckParse.parse("[1,2,3]", "12025550143") is ScamCallCheckParseOutcome.Malformed)
    }

    @Test fun `deeply nested answer is refused instead of overflowing the stack`() {
        val levels = 30_000 // about the most that fits into the 64 KiB answer limit
        val arrays = withPhone("12025550143", """"risk":{"level":"suspicious"},"x":""" + "[".repeat(levels) + "]".repeat(levels) + "}")
        val objects = "{\"a\":".repeat(10_000) + "1" + "}".repeat(10_000)
        // a lone quote in a single-quoted name hides the brackets from a strict count
        val lenient = "{'\"':" + "[".repeat(levels) + "]".repeat(levels) + "}"
        for (body in listOf(arrays, objects, "[".repeat(60_000), lenient)) {
            assertTrue(ScamCallCheckParse.parse(body, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        }
    }

    @Test fun `brackets inside a comment do not count as nesting`() {
        val comment = "[{".repeat(100) + "\\\"" + "[".repeat(100)
        val l = parsed(withPhone("12025550143", """"risk":{"level":"suspicious"},"community":{"reportCount":3,"reports":[{"comment":"$comment"}]}}"""))
        assertTrue(l.riskSuspicious)
        assertEquals(3, l.reportCount)
    }
}
