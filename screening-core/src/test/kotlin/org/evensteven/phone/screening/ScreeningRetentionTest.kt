package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * WORK541 - bounded retention with a call-lifecycle horizon, without
 * reaccepting replayed callbacks. Adversarial deterministic traces.
 * TEMP-SCRATCH: no role activation.
 */
class ScreeningRetentionTest {

    // ---------- memory bound ----------
    @Test
    fun memory_bound_across_many_lifecycles() {
        val d = ResponseDispatcher()
        var peak = 0
        repeat(10_000) { i ->
            val token = d.beginCall("call-$i")!!
            peak = maxOf(peak, d.retainedCount())
            d.dispatch(token, ScreeningOutcome.Allow) {}
            d.endCall(token)
        }
        assertEquals("nothing retained after the lifecycles", 0, d.retainedCount())
        assertEquals("peak bounded by concurrent calls", 1, peak)
    }

    @Test
    fun memory_bound_with_concurrent_active_calls() {
        val d = ResponseDispatcher()
        val tokens = (0 until 100).map { d.beginCall("c$it")!! }
        assertEquals(100, d.retainedCount())
        tokens.forEach { d.endCall(it) }
        assertEquals(0, d.retainedCount())
    }

    // ---------- replayed callbacks are never reaccepted ----------
    @Test
    fun replay_after_end_is_refused() {
        val d = ResponseDispatcher(); var count = 0
        val token = d.beginCall("x")!!
        assertTrue(d.dispatch(token, ScreeningOutcome.Allow) { count++ })
        d.endCall(token)
        assertFalse("replay after the horizon must be refused", d.dispatch(token, ScreeningOutcome.Allow) { count++ })
        assertEquals(1, count)
    }

    @Test
    fun duplicate_within_call_is_refused() {
        val d = ResponseDispatcher(); var count = 0
        val token = d.beginCall("x")!!
        assertTrue(d.dispatch(token, ScreeningOutcome.Allow) { count++ })
        assertFalse(d.dispatch(token, ScreeningOutcome.Allow) { count++ })
        assertEquals(1, count)
        assertEquals("replied state retained within the horizon", 1, d.retainedCount())
    }

    @Test
    fun unknown_call_is_refused() {
        var called = false
        val d = ResponseDispatcher()
        val token = d.beginCall("never")!!
        d.endCall(token)
        assertFalse("ended token refused", d.dispatch(token, ScreeningOutcome.Allow) { called = true })
        assertFalse("never-issued generation refused",
            d.dispatch(CallToken("never", 99), ScreeningOutcome.Allow) { called = true })
        assertFalse(called)
    }

    @Test
    fun begin_twice_refused_and_end_idempotent() {
        val d = ResponseDispatcher()
        val token = d.beginCall("x")!!
        assertNull(d.beginCall("x"))
        d.endCall(token); d.endCall(token)
        assertEquals(0, d.retainedCount())
    }

    @Test
    fun no_response_sends_nothing_and_keeps_awaiting() {
        val d = ResponseDispatcher(); var count = 0
        val token = d.beginCall("x")!!
        assertFalse(d.dispatch(token, ScreeningOutcome.NoResponse) { count++ })
        assertEquals(0, count)
        assertEquals(1, d.retainedCount())
        assertTrue(d.dispatch(token, ScreeningOutcome.Allow) { count++ })
        assertEquals(1, count)
    }

    // ---------- role-loss isolation ----------
    @Test
    fun role_loss_does_not_leak_across_calls() {
        val d = ResponseDispatcher(); var a = 0; var b = 0
        val ta = d.beginCall("A")!!; val tb = d.beginCall("B")!!
        assertTrue(d.dispatch(ta, ScreeningOutcome.Allow) { a++ })
        d.endCall(ta)                        // role lost: lifecycle closed
        assertFalse("stale A replay refused", d.dispatch(ta, ScreeningOutcome.Allow) { a++ })
        assertTrue("B unaffected", d.dispatch(tb, ScreeningOutcome.Allow) { b++ })
        assertEquals(1, a)
        assertEquals(1, b)
    }

    // ---------- stale call isolation ----------
    @Test
    fun stale_call_isolation_with_interleaved_lifecycles() {
        val d = ResponseDispatcher(); val sent = mutableListOf<String>()
        val told = d.beginCall("old")!!; val tnew = d.beginCall("new")!!
        assertTrue(d.dispatch(told, ScreeningOutcome.Allow) { sent += "old" })
        d.endCall(told)
        assertTrue(d.dispatch(tnew, ScreeningOutcome.Allow) { sent += "new" })
        assertFalse(d.dispatch(told, ScreeningOutcome.Allow) { sent += "old-replay" })
        assertEquals(listOf("old", "new"), sent)
    }

    // ---------- adversarial deterministic trace ----------
    @Test
    fun adversarial_trace_invariants() {
        val rnd = Random(541L)
        val d = ResponseDispatcher()
        val responded = mutableMapOf<String, Int>()
        val ended = mutableSetOf<String>()
        val open = mutableListOf<CallToken>()
        repeat(5_000) {
            when (rnd.nextInt(4)) {
                0 -> {
                    val id = "t${rnd.nextInt(50)}"
                    if (id !in ended && open.none { it.callId == id }) {
                        d.beginCall(id)?.let { open += it }
                    }
                }
                1 -> if (open.isNotEmpty()) {
                    val token = open[rnd.nextInt(open.size)]
                    d.dispatch(token, ScreeningOutcome.Allow) { responded.merge(token.callId, 1, Int::plus) }
                }
                2 -> if (open.isNotEmpty()) {
                    val token = open.removeAt(rnd.nextInt(open.size))
                    d.endCall(token); ended += token.callId
                }
                else -> {
                    val id = "t${rnd.nextInt(50)}"
                    val token = open.firstOrNull { it.callId == id } ?: CallToken(id, -1L)
                    d.dispatch(token, ScreeningOutcome.Allow) { responded.merge(id, 1, Int::plus) }
                }
            }
            assertTrue("at most one response per id: $responded", responded.values.all { it <= 1 })
            assertEquals("retained equals active calls", open.size, d.retainedCount())
        }
        assertEquals("retained equals active calls at end", open.size, d.retainedCount())
    }
}
