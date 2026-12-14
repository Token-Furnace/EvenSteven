package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WORK563 - race: late contact lookup vs timeout, endCall and recycled callId.
 * Immutable generations prevent an old result from rejecting a new saved call.
 * TEMP-SCRATCH: no role activation.
 */
class ScreeningGenerationTest {

    private fun dispatchCount(d: ResponseDispatcher, token: CallToken, outcome: ScreeningOutcome): Int {
        var sent = 0
        if (d.dispatch(token, outcome) { sent++ }) Unit
        return sent
    }

    @Test
    fun recycled_call_id_gets_new_generation() {
        val d = ResponseDispatcher()
        val first = d.beginCall("call-1")!!
        d.endCall(first)
        val second = d.beginCall("call-1")!!
        assertEquals("call-1", second.callId)
        assertNotEquals("generation must not be reused", first.generation, second.generation)
    }

    @Test
    fun LATE_RESULT_old_generation_cannot_reject_new_saved_call() {
        val d = ResponseDispatcher()
        // First call: unsaved, slow contact lookup starts.
        val lookupToken = d.beginCall("recycled-id")!!
        // Call ends (user hung up) and the id is recycled for a NEW call from a saved contact.
        d.endCall(lookupToken)
        val newToken = d.beginCall("recycled-id")!!
        // The old lookup finishes late with a REJECT decision.
        var newCallSent = 0
        assertFalse("old generation must be refused",
            d.dispatch(lookupToken, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { })
        // The new saved call can still ring.
        assertTrue(d.dispatch(newToken, ScreeningOutcome.Allow) { newCallSent++ })
        assertEquals(1, newCallSent)
    }

    @Test
    fun stale_end_cannot_close_new_generation() {
        val d = ResponseDispatcher()
        val old = d.beginCall("x")!!
        d.endCall(old)
        val new = d.beginCall("x")!!
        assertFalse("stale end must be refused", d.endCall(old))
        assertEquals(1, d.retainedCount())
        assertTrue(d.dispatch(new, ScreeningOutcome.Allow) { })
    }

    @Test
    fun one_response_per_generation() {
        val d = ResponseDispatcher()
        val token = d.beginCall("x")!!
        assertTrue(d.dispatch(token, ScreeningOutcome.Allow) { })
        assertFalse(d.dispatch(token, ScreeningOutcome.Allow) { })
        assertFalse(d.dispatch(token, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { })
    }

    @Test
    fun deadline_equality_and_late_result_are_refused() {
        var now = 0L
        val d = ResponseDispatcher(clockMs = { now })
        val token = d.beginCall("x", deadlineMs = 100)!!
        now = 99
        assertTrue("before deadline", d.dispatch(token, ScreeningOutcome.Allow) { })
        val late = d.beginCall("y", deadlineMs = 100)!!
        now = 100
        assertFalse("equality deadline fails open (no response)", d.dispatch(late, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { })
        now = 101
        assertFalse("after deadline", d.dispatch(late, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { })
    }

    @Test
    fun late_contact_lookup_after_timeout_does_not_reject() {
        var now = 0L
        val d = ResponseDispatcher(clockMs = { now })
        val token = d.beginCall("slow", deadlineMs = 50)!!
        now = 60                              // timeout passed while lookup ran
        assertFalse("late lookup result must not reach Telecom",
            d.dispatch(token, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { })
        assertTrue("call still awaiting within its lifecycle", d.retainedCount() == 1)
        d.endCall(token)
        assertEquals(0, d.retainedCount())
    }

    @Test
    fun bounded_cleanup_with_recycled_ids() {
        val d = ResponseDispatcher()
        repeat(10_000) { i ->
            val token = d.beginCall("same-id")!!
            d.endCall(token)
            if (i % 1000 == 0) assertEquals(0, d.retainedCount())
        }
        assertEquals(0, d.retainedCount())
    }

    @Test
    fun concurrent_begin_same_id_yields_single_generation() {
        val d = ResponseDispatcher()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        val tokens = java.util.Collections.synchronizedList(mutableListOf<CallToken?>())
        repeat(100) { pool.submit { tokens.add(d.beginCall("race")) } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, tokens.count { it != null })
        assertEquals(1, d.retainedCount())
    }

    @Test
    fun NAIVE_callId_only_dispatcher_would_reject_new_saved_call() {
        // Control showing the bug class the generation fixes: id-only bookkeeping.
        val replied = mutableSetOf<String>()
        fun naiveDispatch(id: String): Boolean = replied.add(id)
        assertTrue(naiveDispatch("recycled-id"))       // old lookup rejects
        assertFalse("new saved call blocked by stale id-only state", naiveDispatch("recycled-id"))
        // Generation-aware dispatcher does not suffer this:
        val d = ResponseDispatcher()
        val old = d.beginCall("recycled-id")!!
        d.endCall(old)
        val fresh = d.beginCall("recycled-id")!!
        assertTrue(d.dispatch(fresh, ScreeningOutcome.Allow) { })
    }
}
