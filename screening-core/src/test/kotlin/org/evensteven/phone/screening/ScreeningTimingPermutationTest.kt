package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * WORK517 - #38 ordering resolution and exhaustive timing permutations.
 * TEMP-SCRATCH: no role activation.
 *
 * Resolved ordering: role/permission loss > staleness > deadline > policy.
 *  - after a role or permission loss no API call is made (NoResponse);
 *  - a stale but still authorized snapshot fails open (Allow), never rejects;
 *  - the inclusive deadline fails open (Allow);
 *  - otherwise the policy decision applies exactly once.
 */
class ScreeningTimingPermutationTest {

    private val enabled = ScreeningConfig(enabled = true, rejectUnknown = true)

    private fun call() = IncomingCall("+12045550199", CallerPresentation.ALLOWED, CallerIdentity.Unsaved)

    private fun snap(
        now: Long = 0,
        held: Boolean = true,
        perm: Boolean = true,
        stale: Boolean = false,
        available: Boolean = true,
        own: Boolean = true,
    ) = RoleSnapshot(
        takenAtMs = if (stale) now - 10_000 else now,
        sdkInt = 35,
        roleAvailable = available,
        roleHeld = held,
        ownComponentEligible = own,
        screeningPermissionGranted = perm
    )

    @Test
    fun exhaustive_timing_permutations_obey_invariants() {
        var n = 0
        for (startHeld in listOf(true, false))
        for (startPerm in listOf(true, false))
        for (startStale in listOf(false, true))
        for (mid in listOf("NONE", "ROLE_LOST", "PERM_LOST", "BOTH"))
        for (afterStale in listOf(false, true))
        for (timing in listOf("BEFORE", "EQUAL", "AFTER")) {
            n++
            val midHeld = startHeld && mid != "ROLE_LOST" && mid != "BOTH"
            val midPerm = startPerm && mid != "PERM_LOST" && mid != "BOTH"
            val queued = ArrayDeque<RoleSnapshot>()
            queued.add(snap(now = 0, held = startHeld, perm = startPerm, stale = startStale))
            queued.add(snap(now = 100, held = midHeld, perm = midPerm, stale = afterStale))
            val afterNow = when (timing) { "BEFORE" -> 99L; "EQUAL" -> 100L; else -> 101L }
            val times = ArrayDeque(listOf(0L, afterNow))
            val out = ScreeningCoordinator(
                snapshots = object : RoleSnapshotSource {
                    override fun snapshot(nowMs: Long) = queued.removeFirst()
                },
                config = enabled,
                clockMs = { times.removeFirst() },
                budgetMs = 100,
            ).onIncomingCall(call())

            val startAuthorized = startHeld && startPerm
            val midAuthorized = midHeld && midPerm
            val expected = when {
                !startAuthorized -> ScreeningOutcome.NoResponse
                startStale -> ScreeningOutcome.Allow
                !midAuthorized -> ScreeningOutcome.NoResponse
                afterStale -> ScreeningOutcome.Allow
                afterNow >= 100 -> ScreeningOutcome.Allow
                else -> ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)
            }
            val label = "#$n startHeld=$startHeld startPerm=$startPerm startStale=$startStale " +
                "mid=$mid afterStale=$afterStale timing=$timing"
            assertEquals(label, expected, out)

            // Invariant 1: no API call after an OBSERVED role/permission loss.
            // A stale start snapshot short-circuits to Allow (documented fail-open)
            // before any recheck, so it cannot observe a mid-flight loss.
            if (startAuthorized && !startStale && !midAuthorized) {
                assertTrue("no API call after loss $label", out == ScreeningOutcome.NoResponse)
            }
            // Documented short-circuit: stale start while authorized -> Allow.
            if (startAuthorized && startStale) {
                assertEquals("stale start fails open $label", ScreeningOutcome.Allow, out)
            }
            // Invariant 2: never reject with stale/unauthorized/expired state.
            val reject = out is ScreeningOutcome.Reject || out is ScreeningOutcome.SilentReject
            if (reject) {
                assertTrue("reject requires fresh authorized state $label",
                    startAuthorized && midAuthorized && !startStale && !afterStale && afterNow < 100)
            }
        }
        assertEquals("all permutations executed", 2 * 2 * 2 * 4 * 2 * 3, n)
    }

    @Test
    fun stale_and_revoked_at_recheck_prefers_no_response() {
        val queued = ArrayDeque<RoleSnapshot>()
        queued.add(snap(now = 0))
        queued.add(snap(now = 100, held = false, stale = true))   // both stale and revoked
        val times = ArrayDeque(listOf(0L, 100L))
        val out = ScreeningCoordinator(
            snapshots = object : RoleSnapshotSource {
                override fun snapshot(nowMs: Long) = queued.removeFirst()
            },
            config = enabled,
            clockMs = { times.removeFirst() },
            budgetMs = 100,
        ).onIncomingCall(call())
        assertEquals("role loss outranks staleness", ScreeningOutcome.NoResponse, out)
    }

    // ---------- exactly-once lawful response ----------
    @Test
    fun duplicate_reply_for_same_call_is_refused() {
        val sent = mutableListOf<ScreeningOutcome>()
        val d = ResponseDispatcher()
        val token = d.beginCall("call-1")!!
        assertTrue(d.dispatch(token, ScreeningOutcome.SilentReject(RejectReason.UNKNOWN)) { sent += it })
        assertFalse("second reply must be refused", d.dispatch(token, ScreeningOutcome.Allow) { sent += it })
        assertEquals(1, sent.size)
    }

    @Test
    fun no_response_dispatches_nothing() {
        val d = ResponseDispatcher()
        var called = false
        val token = d.beginCall("call-2")!!
        assertFalse(d.dispatch(token, ScreeningOutcome.NoResponse) { called = true })
        assertFalse(called)
    }

    @Test
    fun concurrent_duplicate_callbacks_dispatch_exactly_once() {
        val d = ResponseDispatcher()
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(8)
        val token = d.beginCall("call-3")!!
        repeat(100) { pool.submit { d.dispatch(token, ScreeningOutcome.Allow) { count.incrementAndGet() } } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(1, count.get())
    }

    @Test
    fun distinct_calls_each_dispatch_once() {
        val d = ResponseDispatcher()
        val sent = AtomicInteger()
        for (i in 1..50) {
            val token = d.beginCall("call-$i")!!
            assertTrue(d.dispatch(token, ScreeningOutcome.Allow) { sent.incrementAndGet() })
        }
        assertEquals(50, sent.get())
    }
}
