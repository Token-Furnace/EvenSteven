package org.evensteven.phone.screening.scamcallcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

/**
 * ES-PEI23 ENGINE RACE FIX deterministic interleavings (finding 317-super engine
 * lines 91-125 at the pre-fix head): reused-id stale end (R1) and response
 * after end between read/compute (R2). Made-up numbers only.
 */
class ScamCallCheckEngineRaceTest {

    private class StepTransport : ScamCallCheckTransport {
        val gets = mutableListOf<String>()
        val handlers = mutableListOf<(code: Int, body: String?) -> Unit>()
        var cancelled = 0
        override fun get(digits: String, onResponse: (code: Int, body: String?) -> Unit, recheck: () -> Boolean) {
            if (!recheck()) { cancelled++; onResponse(-1, null); return }
            gets.add(digits)
            handlers.add(onResponse)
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

    private fun engine(t: StepTransport): ScamCallCheckEngine = ScamCallCheckEngine(
        transport = t,
        transmission = { true },
        clockMs = { 1_000L },
        timeoutMs = 3_000L,
        logCategory = {},
    )

    @Test
    fun `R1 reused id delayed old endCall never removes the new call pending state must survive`() {
        val t = StepTransport()
        val e = engine(t)
        val capA = Capture()
        val capB = Capture()
        // OLD call A owns id X with its per-call token; its endCall is delayed.
        val genA = e.startLookup("X", "12025550143", capA, { true }, token = 111L)
        assertEquals(1, t.handlers.size)
        // NEW call B reuses id X with its own token before A's endCall fires.
        val genB = e.startLookup("X", "12025550144", capB, { true }, token = 222L)
        assertTrue(genB > genA)
        // the delayed endCall for the OLD call fires now
        e.endCall("X", 111L)
        // B state must SURVIVE: its pending slot is intact and owns the id
        assertEquals(genB, e.generationOf("X") ?: -1L)
        // B's own response delivers exactly once
        t.handlers[1](200, hitBody("12025550144"))
        assertEquals(1, capB.results.size)
        assertEquals("X", capB.results[0].first)
        // A's stale late response is discarded with zero chip actions
        t.handlers[0](200, hitBody("12025550143"))
        assertTrue(capA.results.isEmpty())
        assertTrue(capA.unavailable.isEmpty())
        // a replay of B's delivered pair cannot double-deliver
        e.onResponse("X", genB, 200, hitBody("12025550144"), token = 222L)
        assertEquals(1, capB.results.size)
    }

    @Test
    fun `R1 token mismatch endCall never removes a foreign owners pending`() {
        val t = StepTransport()
        val e = engine(t)
        val cap = Capture()
        val gen = e.startLookup("X", "12025550143", cap, { true }, token = 777L)
        e.endCall("X", 888L) // some other call instance's token
        assertEquals(gen, e.generationOf("X") ?: -1L)
        t.handlers[0](200, hitBody("12025550143"))
        assertEquals(1, cap.results.size)
    }

    @Test
    fun `R2 response attempt after end zero chip actions removal winner discarded`() {
        val t = StepTransport()
        val e = engine(t)
        val cap = Capture()
        val gen = e.startLookup("X", "12025550143", cap, { true }, token = 333L)
        e.endCall("X", 333L) // the end wins before any response attempt
        // delivery attempt after end: zero chip actions, removal winner stands
        e.onResponse("X", gen, 200, hitBody("12025550143"), token = 333L)
        assertTrue(cap.results.isEmpty())
        assertTrue(cap.unavailable.isEmpty())
        // through the transport handler as well (answer decline during lookup)
        t.handlers[0](200, hitBody("12025550143"))
        assertTrue(cap.results.isEmpty())
        assertTrue(cap.unavailable.isEmpty())
        // wrong-token attempt after end also zero chip
        e.onResponse("X", gen, 200, hitBody("12025550143"), token = 444L)
        assertTrue(cap.results.isEmpty())
        assertTrue(cap.unavailable.isEmpty())
    }

    @Test
    fun `R2 concurrent same pair replays prove exactly one winner one delivery`() {
        val t = StepTransport()
        val e = engine(t)
        val cap = Capture()
        val gen = e.startLookup("X", "12025550143", cap, { true }, token = 555L)
        val threads = mutableListOf<Thread>()
        val go = CountDownLatch(1)
        repeat(8) {
            threads.add(Thread {
                go.await()
                repeat(50) {
                    e.onResponse("X", gen, 200, hitBody("12025550143"), token = 555L)
                }
            }.apply { isDaemon = true })
        }
        threads.forEach { it.start() }
        go.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals("exactly one winner delivers exactly once", 1, cap.results.size)
        assertTrue(cap.unavailable.isEmpty())
    }

    @Test
    fun `R2 end versus response race single winner either delivers before end or end wins discarded`() {
        val t = StepTransport()
        val e = engine(t)
        val cap = Capture()
        val gen = e.startLookup("X", "12025550143", cap, { true }, token = 666L)
        val threads = mutableListOf<Thread>()
        val go = CountDownLatch(1)
        repeat(4) {
            threads.add(Thread {
                go.await()
                repeat(25) { e.endCall("X", 666L) }
            }.apply { isDaemon = true })
        }
        repeat(4) {
            threads.add(Thread {
                go.await()
                repeat(25) {
                    e.onResponse("X", gen, 200, hitBody("12025550143"), token = 666L)
                }
            }.apply { isDaemon = true })
        }
        threads.forEach { it.start() }
        go.countDown()
        threads.forEach { it.join(10_000) }
        // either the response delivered before the end won, or the end won and
        // every response attempt was discarded - never both, exactly one winner
        assertTrue("at most one delivery", cap.results.size <= 1)
        assertEquals("end never chips unavailable", 0, cap.unavailable.size)
    }
}
