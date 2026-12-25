package org.evensteven.phone.screening.scamcallcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 ENGINE: callId-bound async, bounded timeout, discard rules
 * (spec lines 10/16/17). Fake clock; made-up numbers only.
 */
class ScamCallCheckEngineTest {

    private class FakeTransport : ScamCallCheckTransport {
        val requests = mutableListOf<String>()
        var handler: ((code: Int, body: String?) -> Unit)? = null
        var cancelled = 0
        override fun get(digits: String, onResponse: (code: Int, body: String?) -> Unit, recheck: () -> Boolean) {
            if (!recheck()) { cancelled++; onResponse(-1, null); return }
            requests.add(digits)
            handler = onResponse
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<Pair<String, ScamCallCheckLookup>>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) {
            results.add(callId to lookup)
        }
        override fun onLookupUnavailable(callId: String) {
            unavailable.add(callId)
        }
    }

    private fun hitBody(digits: String) =
        """{"phoneNumber":{"e164":"+$digits","digits":"$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7},"links":{"canonical":"https://scamcallcheck.com/number/$digits"}}"""

    private fun engine(
        transport: FakeTransport,
        clock: MutableList<Long>,
        gate: Boolean = true,
        timeoutMs: Long = 3_000L,
    ): ScamCallCheckEngine = ScamCallCheckEngine(
        transport = transport,
        transmission = { gate },
        clockMs = { clock[0] },
        timeoutMs = timeoutMs,
        logCategory = {},
    )

    @Test fun `startLookup returns immediately and requests digits-only path`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        assertEquals(listOf("12025550143"), t.requests)
        assertTrue(cap.results.isEmpty())
    }

    @Test fun `gate off never transmits`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock, gate = false)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        assertTrue(t.requests.isEmpty())
        assertEquals(listOf("call-1"), cap.unavailable)
    }

    @Test fun `blank callId or digits unavailable without request`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("", "12025550143", cap)
        e.startLookup("call-1", "", cap)
        assertTrue(t.requests.isEmpty())
        assertEquals(2, cap.unavailable.size)
    }

    @Test fun `suspicious hit delivered bound to callId`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        t.handler!!(200, hitBody("12025550143"))
        assertEquals(1, cap.results.size)
        assertEquals("call-1", cap.results[0].first)
        assertTrue(cap.results[0].second.riskSuspicious)
        assertEquals(7, cap.results[0].second.reportCount)
    }

    @Test fun `non 200 unavailable without parse`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        t.handler!!(400, """{"error":"Invalid or non-canonical number"}""")
        assertTrue(cap.results.isEmpty())
        assertEquals(listOf("call-1"), cap.unavailable)
    }

    @Test fun `network error unavailable`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        t.handler!!(-1, null)
        assertTrue(cap.results.isEmpty())
        assertEquals(listOf("call-1"), cap.unavailable)
    }

    @Test fun `malformed body unavailable`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        t.handler!!(200, "{oops")
        assertTrue(cap.results.isEmpty())
        assertEquals(listOf("call-1"), cap.unavailable)
    }

    @Test fun `bound timeout fake clock discards late result silently`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock, timeoutMs = 3_000L)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        clock[0] = 1_000L + 3_000L // deadline reached: late
        t.handler!!(200, hitBody("12025550143"))
        assertTrue(cap.results.isEmpty())
        assertTrue(cap.unavailable.isEmpty()) // discarded silently, log category only
    }

    @Test fun `response inside bound delivered`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock, timeoutMs = 3_000L)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        clock[0] = 1_000L + 2_999L
        t.handler!!(200, hitBody("12025550143"))
        assertEquals(1, cap.results.size)
    }

    @Test fun `stale callId superseded lookup discarded`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap) // older generation
        val first = t.handler!!
        e.startLookup("call-1", "12025550144", cap) // newer supersedes
        first(200, hitBody("12025550143"))
        assertTrue(cap.results.isEmpty())
        // the newer lookup still gets its own response
        t.handler!!(200, hitBody("12025550144"))
        assertEquals(1, cap.results.size)
        assertEquals("12025550144", cap.results[0].second.canonicalLink.substringAfterLast("/"))
    }

    @Test fun `late-result discard separate from wrong-call`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        e.onResponseFor("call-1", "12025550199", 200, hitBody("12025550199")) // wrong digits
        assertTrue(cap.results.isEmpty())
        e.onResponseFor("call-1", "12025550143", 200, hitBody("12025550143")) // right digits
        assertEquals(1, cap.results.size)
    }

    @Test fun `wrong-call response for another callId discarded`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-A", "12025550143", cap)
        // a response bound to a different callId never delivers to call-A
        e.onResponse("call-B", 7L, 200, hitBody("12025550144"))
        assertTrue(cap.results.isEmpty())
        // the real response still delivers
        t.handler!!(200, hitBody("12025550143"))
        assertEquals(1, cap.results.size)
        assertEquals("call-A", cap.results[0].first)
    }
    @Test fun `remove winner CAS binds token and generation both wrong token callback never removes winner`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        val gen = e.startLookup("call-tok-1", "12025550143", cap, token = 777L)
        // a response carrying the wrong token for this generation never removes or delivers
        e.onResponse("call-tok-1", gen, 200, hitBody("12025550143"), token = 888L)
        assertTrue(cap.results.isEmpty())
        // the winner pending entry (token 777 bound to gen) is intact: its own transport response delivers exactly once
        t.handler!!(200, hitBody("12025550143"))
        assertEquals(1, cap.results.size)
        // a replay of the delivered pair cannot double-deliver (winner already taken by the token+generation CAS)
        e.onResponse("call-tok-1", gen, 200, hitBody("12025550143"), token = 777L)
        assertEquals(1, cap.results.size)
    }

    @Test fun `endCall expires pending with the call`() {
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = engine(t, clock)
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        e.endCall("call-1", 0L)
        t.handler!!(200, hitBody("12025550143"))
        assertTrue(cap.results.isEmpty())
        assertTrue(cap.unavailable.isEmpty())
    }

    @Test fun `no digits in category logs pin`() {
        val categories = mutableListOf<String>()
        val t = FakeTransport()
        val clock = mutableListOf(1_000L)
        val e = ScamCallCheckEngine(
            transport = t,
            transmission = { true },
            clockMs = { clock[0] },
            logCategory = { categories.add(it) },
        )
        val cap = Capture()
        e.startLookup("call-1", "12025550143", cap)
        clock[0] = 9_999L
        t.handler!!(200, hitBody("12025550143"))
        e.onResponseFor("call-9", "12025550199", 200, null)
        e.endCall("call-2", 0L)
        e.onResponse("call-3", 99L, 200, null)
        for (c in categories) {
            assertFalse("category $c contains digits", c.any { it.isDigit() })
            assertFalse("category $c contains a number", Regex("[0-9]").containsMatchIn(c))
        }
    }
}
