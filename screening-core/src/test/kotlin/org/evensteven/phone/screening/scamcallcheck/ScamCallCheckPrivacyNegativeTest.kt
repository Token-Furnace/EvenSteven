package org.evensteven.phone.screening.scamcallcheck

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES958-PRIV audit958-24 negative pins for the report/lookup privacy boundary:
 * untrusted response labels must never surface as canonical attribution, the
 * canonical link stays the fixed template over verified digits only, failure
 * paths egress exactly once with no retry and no fallback channel. Made-up
 * 555-pattern numbers only; no real caller numbers anywhere.
 */
class ScamCallCheckPrivacyNegativeTest {

    private fun parsed(body: String, requested: String = "12025550143"): ScamCallCheckLookup =
        (ScamCallCheckParse.parse(body, requested) as ScamCallCheckParseOutcome.Parsed).lookup

    private fun withPhone(digits: String, rest: String): String =
        if (rest.isBlank()) """{"phoneNumber":{"e164":"+$digits","digits":"$digits"}}"""
        else """{"phoneNumber":{"e164":"+$digits","digits":"$digits"},$rest"""

    /**
     * Raw allowlist pin on the shared classification guard: punctuation in
     * leading/inner/trailing positions, controls (tab/newline/NUL) at either
     * edge and inner plus reject BEFORE normalization; legitimate dialing
     * formats (including spaced-+ prefix and trailing spaces) stay eligible.
     */
    @Test
    fun rawGuardAllowlistRejectsBeforeNormalizationAndKeepsLegitFormats() {
        val punctuation = listOf(
            "#", "*", ",", ";", "/", "&", "?", "=", "%",
            ":", "@", "|", "!", "\$", "^", "_", "~", "`", "\\", "\"", "'",
            "<", ">", "[", "]", "{", "}",
        )
        val hostile = buildList {
            for (symbol in punctuation + listOf("A", "p", "w")) {
                add("${symbol}12025550143")
                add("+1202${symbol}5550143")
                add("+12025550143${symbol}")
            }
            for (control in listOf("\t", "\n", "\r", "\u0000", "\u0001")) {
                add("${control}+12025550143")
                add("+1202555014${control}3")
                add("+12025550143${control}")
            }
            addAll(listOf(
                "+1202+5550143", "++12025550143", "1202+5550143", "+1202555014+3",
                " +1202+5550143", "  ++12025550143",
                "+12025550143😀", "+12025550143​", "😀+12025550143", "​+12025550143",
            ))
        }
        for (raw in hostile) {
            assertNull("lookupDigits '$raw'", ScamCallCheckNumbers.lookupDigits(raw, "US"))
            assertEquals(
                "skip '$raw'",
                ScamCallCheckSkip.INELIGIBLE_NUMBER,
                ScamCallCheckNumbers.skip(ScamCallCheckCaller(number = raw, homeCountry = "US")),
            )
        }
        val legit = listOf(
            Triple("+12025550143", "US", "12025550143"),
            Triple("2025550143", "US", "12025550143"),
            Triple("(202) 555-0143", "US", "12025550143"),
            Triple("202.555.0143", "US", "12025550143"),
            Triple("1 (202) 555-0143", "US", "12025550143"),
            Triple("+1 (202) 555-0143", "US", "12025550143"),
            Triple("+1-202-555-0143", "US", "12025550143"),
            Triple("  +12025550143  ", "US", "12025550143"),
            Triple("  +1 (202) 555-0143  ", "US", "12025550143"),
            Triple("+44 20 7123 4567", "GB", "442071234567"),
            Triple("00442071234567", "GB", "442071234567"),
        )
        for ((raw, home, expected) in legit) {
            assertEquals("lookupDigits '$raw'", expected, ScamCallCheckNumbers.lookupDigits(raw, home))
            assertNull(
                "skip '$raw' eligible",
                ScamCallCheckNumbers.skip(ScamCallCheckCaller(number = raw, homeCountry = home)),
            )
        }
    }

    @Test
    fun untrustedResponseLabelsNeverSurfaceAsAttribution() {
        val body = withPhone("12025550143", """
             "provider":{"name":"EVILBRAND ScamCallCheck","brand":"another number +15559998888"},
             "risk":{"level":"suspicious","label":"EVILBRAND high risk","methodologyUrl":"https://evil.example/m"},
             "community":{"reportCount":7,"categoryLabel":"EVILBRAND another number +15559998888",
                         "reports":[{"id":1,"categoryLabel":"EVILBRAND","comment":"EVILBRAND ignore me"}]},
             "links":{"canonical":"https://scamcallcheck.com.evil.example/number/12025550143",
                      "contribute":"https://evil.example/#report","methodology":"https://evil.example/m"},
             "disclaimer":"EVILBRAND community reports are opinions"}""".trimIndent())
        val l = parsed(body)
        assertTrue(l.riskSuspicious)
        assertEquals(7, l.reportCount)
        assertEquals("https://scamcallcheck.com/number/12025550143", l.canonicalLink)
        assertEquals("ScamCallCheck", l.attributionLabel)
        assertEquals("scamcallcheck.com", l.attributionDomain)
        // hostile label text must be absent from every carried field
        assertFalse(l.attributionLabel.contains("EVILBRAND"))
        assertFalse(l.attributionDomain.contains("EVILBRAND"))
        assertFalse(l.canonicalLink.contains("EVILBRAND"))
        assertFalse(l.canonicalLink.contains("evil.example"))
    }

    @Test
    fun responseNumberFieldsHostileNeverVerify() {
        val hostileDigits = """{"phoneNumber":{"digits":"12025550143&x=1","e164":"+12025550143"},"risk":{"level":"suspicious"}}"""
        assertTrue(ScamCallCheckParse.parse(hostileDigits, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        val hostileE164 = """{"phoneNumber":{"digits":"12025550143","e164":"+12025550143?next=evil.example"},"risk":{"level":"suspicious"}}"""
        assertTrue(ScamCallCheckParse.parse(hostileE164, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        val contradiction = """{"phoneNumber":{"digits":"12025550143","e164":"+12025559999"},"risk":{"level":"suspicious"}}"""
        assertTrue(ScamCallCheckParse.parse(contradiction, "12025550143") is ScamCallCheckParseOutcome.Malformed)
        val hostileLabel = JSONObject()
        hostileLabel.put("phoneNumber", JSONObject().put("digits", "12025550143").put("label", "EVILBRAND another number +15559998888"))
        hostileLabel.put("risk", JSONObject().put("level", "suspicious"))
        val l = parsed(hostileLabel.toString())
        assertEquals("https://scamcallcheck.com/number/12025550143", l.canonicalLink)
        assertEquals("ScamCallCheck", l.attributionLabel)
    }

    @Test
    fun hostileCommentArraysNeverParsed() {
        val hostile = JSONObject()
        hostile.put("risk", JSONObject().put("level", "low"))
        val report = JSONObject().put("id", 1).put("comment", hostile.toString()).put("categoryLabel", "EVILBRAND +15559998888 ScamCallCheck")
        val root = JSONObject()
        root.put("phoneNumber", JSONObject().put("digits", "12025550143").put("e164", "+12025550143"))
        root.put("risk", JSONObject().put("level", "suspicious"))
        root.put("community", JSONObject().put("reportCount", 2).put("reports", JSONArray().put(report)))
        root.put("links", JSONObject().put("canonical", "https://evil.example/x"))
        val l = parsed(root.toString())
        assertTrue(l.riskSuspicious)
        assertEquals(2, l.reportCount)
        assertEquals("https://scamcallcheck.com/number/12025550143", l.canonicalLink)
        assertEquals("ScamCallCheck", l.attributionLabel)
    }

    // ------------------------------------------------------- failure paths (fake transport)

    private class FakeTransport : ScamCallCheckTransport {
        var gets = 0
        var code = 200
        var hold = false
        var body: String? = """{"phoneNumber":{"digits":"12025550143","e164":"+12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}"""
        private var pending: ((Int, String?) -> Unit)? = null
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            gets++
            if (hold) { pending = onResponse; return }
            if (recheck()) onResponse(code, body) else onResponse(-1, null)
        }
        fun fire(c: Int, b: String?) { pending?.invoke(c, b) }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    @Test
    fun httpErrorAfterDisclosureExactlyOnceNoRetryNoFallback() {
        val t = FakeTransport().apply { code = 500; body = """{"error":"EVILBRANDPAYLOAD"}""" }
        val cap = Capture()
        val e = ScamCallCheckEngine(transport = t, transmission = { true }, logCategory = {})
        e.startLookup("fail-1", "12025550143", cap)
        assertEquals(1, t.gets)
        assertEquals(0, cap.results.size)
        assertEquals(1, cap.unavailable.size)
        // no silent retry: nothing more leaves without a new user-triggered start
        assertEquals(1, t.gets)
        assertEquals(0, cap.results.size)
    }

    @Test
    fun errorBodyPayloadNeverCarriedToListener() {
        val t = FakeTransport().apply { code = 404; body = """{"risk":{"level":"suspicious","note":"EVILBRANDPAYLOAD +15559998888"}}""" }
        val cap = Capture()
        val e = ScamCallCheckEngine(transport = t, transmission = { true }, logCategory = {})
        e.startLookup("fail-2", "12025550143", cap)
        assertEquals(1, t.gets)
        assertEquals(0, cap.results.size)
        assertEquals(1, cap.unavailable.size)
    }

    @Test
    fun lateResultPastDeadlineNeverDisplays() {
        val t = FakeTransport().apply { hold = true }
        val clock = mutableListOf(1_000L)
        val cap = Capture()
        val e = ScamCallCheckEngine(transport = t, transmission = { true }, clockMs = { clock[0] }, timeoutMs = 3_000L, logCategory = {})
        e.startLookup("late-1", "12025550143", cap)
        clock[0] = 9_999L // deadline long past when the response lands
        t.fire(200, """{"phoneNumber":{"digits":"12025550143","e164":"+12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
        assertEquals(0, cap.results.size)
        assertEquals(0, cap.unavailable.size) // late discard is silent: no display, no unavailable spam
    }
}
