package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * WORK597 - deterministic simultaneous callbacks, process recreation and
 * timeout extensions of the work563 generation dispatcher.
 * TEMP-SCRATCH: no role activation.
 */
class ScreeningProcessAndConcurrencyTest {

    // ---------- process recreation ----------
    @Test
    fun process_recreation_old_token_must_be_refused() {
        // Process 1 issues a token, then the process dies.
        val before = ResponseDispatcher()
        val oldToken = before.beginCall("recycled-id")!!
        // Process 2 starts with a fresh dispatcher and recycles the same id.
        val after = ResponseDispatcher()
        val newToken = after.beginCall("recycled-id")!!
        var sent = 0
        val accepted = after.dispatch(oldToken, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { sent++ }
        assertFalse("a token from a dead process must never reply", accepted)
        assertEquals(0, sent)
        // The new process generation is still lawful.
        assertTrue(after.dispatch(newToken, ScreeningOutcome.Allow) { sent++ })
        assertEquals(1, sent)
        assertNotEquals("instances must not share an epoch", before.epochId(), after.epochId())
    }

    @Test
    fun process_recreation_old_end_must_not_close_new_call() {
        val before = ResponseDispatcher()
        val oldToken = before.beginCall("x")!!
        val after = ResponseDispatcher()
        after.beginCall("x")!!
        assertFalse("stale end from a dead process", after.endCall(oldToken))
        assertEquals(1, after.retainedCount())
    }

    // ---------- simultaneous callbacks ----------
    @Test
    fun simultaneous_dispatch_same_token_sends_exactly_once() {
        val d = ResponseDispatcher()
        val token = d.beginCall("x")!!
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(16)
        val ready = CountDownLatch(16)
        val go = CountDownLatch(1)
        repeat(16) {
            pool.submit {
                ready.countDown()
                go.await()
                d.dispatch(token, ScreeningOutcome.Allow) { count.incrementAndGet() }
            }
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        go.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals("exactly one lawful response", 1, count.get())
    }

    @Test
    fun simultaneous_dispatch_and_end_never_double_sends() {
        val d = ResponseDispatcher()
        val token = d.beginCall("x")!!
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(2)
        val go = CountDownLatch(1)
        pool.submit { go.await(); d.dispatch(token, ScreeningOutcome.Allow) { count.incrementAndGet() } }
        pool.submit { go.await(); d.endCall(token) }
        go.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertTrue("at most one response", count.get() <= 1)
        assertEquals("lifecycle closed", 0, d.retainedCount())
    }

    @Test
    fun simultaneous_end_and_recycle_never_accepts_old_token() {
        val d = ResponseDispatcher()
        val old = d.beginCall("x")!!
        d.endCall(old)
        val fresh = d.beginCall("x")!!
        var sent = 0
        assertFalse(d.dispatch(old, ScreeningOutcome.Allow) { sent++ })
        assertTrue(d.dispatch(fresh, ScreeningOutcome.Allow) { sent++ })
        assertEquals(1, sent)
    }

    // ---------- timeout ----------
    @Test
    fun timeout_equality_boundary_refuses() {
        var now = 0L
        val d = ResponseDispatcher(clockMs = { now })
        val token = d.beginCall("x", deadlineMs = 100)!!
        now = 100
        assertFalse("equality refuses (fail open)", d.dispatch(token, ScreeningOutcome.Allow) { })
    }

    @Test
    fun timeout_deadline_already_past_at_begin_refuses_immediately() {
        var now = 200L
        val d = ResponseDispatcher(clockMs = { now })
        val token = d.beginCall("x", deadlineMs = 100)!!
        assertFalse(d.dispatch(token, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { })
        d.endCall(token)
        assertEquals(0, d.retainedCount())
    }

    @Test
    fun timeout_refusal_keeps_call_awaiting_until_end() {
        var now = 0L
        val d = ResponseDispatcher(clockMs = { now })
        val token = d.beginCall("x", deadlineMs = 10)!!
        now = 10
        assertFalse(d.dispatch(token, ScreeningOutcome.Allow) { })
        assertEquals(1, d.retainedCount())
        now = 5
        assertTrue("before the deadline the same generation is still lawful", d.dispatch(token, ScreeningOutcome.Allow) { })
    }
}
