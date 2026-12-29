package org.evensteven.phone.telecom

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES958-RING: deterministic JVM timing pins for the SIM ScamCallCheck arm.
 *
 * Exercises the real SIM scheduling core [scheduleSimScamCheckLookup] (the seam
 * [CellularCallManager.armSimScamCheckLookup] reaches after snapshot publish) with a
 * latch-gated capture executor / latch-gated synthetic transport. Proves:
 *  - the SIM arm returns without awaiting while the scam lookup capture is still gated
 *    (ring/publication path is not blocked by the lookup budget), and no suppression occurs;
 *  - a FAILED scam lookup (identity/budget exception, or transport failure) is fail-open:
 *    the arm does not throw and no suppression/side effect blocks the ring path;
 *  - consent OFF/unknown/unreadable sends ZERO requests even while the call rings;
 *  - answered/ended during the async fetch discards before any start (0 GET, no display).
 *
 * Synthetic only: fake transport (no network), made-up 555 numbers, no real contacts/telecom.
 */
class ScamCallCheckSimHookTimingTest {

    private val callId = "sim:scc-timing-1"
    private val number = "18005550143"
    private val lineKey = "sim:1"
    private val memoKey = "$callId|$number"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun offAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.OFF),
    )

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = AtomicInteger(0)
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.incrementAndGet() }
    }

    private class CountingTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            onResponse(
                200,
                """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":2}}""",
            )
        }
    }

    /** Asks for the last check right before sending, as the real transport does. */
    private class RecheckingTransport(private val beforeRecheck: () -> Unit = {}) : ScamCallCheckTransport {
        val asked = AtomicInteger(0)
        val sent = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            beforeRecheck()
            if (recheck()) sent.incrementAndGet()
            asked.incrementAndGet()
            onResponse(-1, null)
        }
    }

    private class ThrowingTransport : ScamCallCheckTransport {
        val fires = AtomicInteger(0)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            fires.incrementAndGet()
            throw RuntimeException("synthetic transport failure")
        }
    }

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.ownerStore = owner
        ScamCallCheckLookups.listener = capture
    }

    @After
    fun tearDown() {
        ScamCallCheckLookups.resetGatesForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callId)
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(10)
        }
    }

    private fun binding() = SimLineBindingSnapshot(
        handleId = "h1", digits = number, lineKey = lineKey, presentation = CallerPresentation.ALLOWED,
    )

    @Test
    fun `sim arm returns without awaiting while capture executor is gated - no suppression`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)

        val execGate = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        exec.execute { execGate.await(5, TimeUnit.SECONDS) }

        val enteredResolve = AtomicBoolean(false)
        val identityFutures = ConcurrentHashMap<String, CompletableFuture<CallerIdentity>>()
        val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
        var token = 0L

        scheduleSimScamCheckLookup(
            id = callId,
            sccNumber = number,
            sccLineKey = lineKey,
            sccConsented = true,
            capturedHandleId = "h1",
            presentation = CallerPresentation.ALLOWED,
            homeCountry = "US",
            afterEmergencyCall = false,
            config = warnAll(),
            executor = exec,
            identityFutures = identityFutures,
            captureGenerations = captureGenerations,
            nextCaptureToken = { ++token },
            memoKey = memoKey,
            resolveIdentity = { _ ->
                enteredResolve.set(true)
                CallerIdentity.Unsaved
            },
            isStillRingingNow = { true },
            currentBinding = { binding() },
            consentStillForCurrentLine = { true },
            stillRinging = { true },
        )

        // The arm returned immediately (no await/join) while the capture executor is still gated.
        assertFalse("identity/budget capture must not have run while executor is gated", enteredResolve.get())
        assertEquals("no scam transport GET before capture runs", 0, transport.fires.get())
        assertTrue("no suppression/result while gated", capture.results.isEmpty())

        // Release capture; the lookup proceeds and dispatches exactly one GET.
        execGate.countDown()
        await(2000) { transport.fires.get() > 0 }
        assertTrue("capture ran after gate release", enteredResolve.get())
        assertEquals("exactly one GET dispatched", 1, transport.fires.get())
        await(2000) { capture.results.isNotEmpty() }
        assertEquals(1, capture.results.size)

        exec.shutdownNow()
    }

    @Test
    fun `sim failed identity lookup is fail-open - arm returns and no suppression`() {
        val capture = Capture()
        val transport = ThrowingTransport()
        install(transport, { warnAll() }, capture)

        val exec = Executors.newSingleThreadExecutor()
        val identityFutures = ConcurrentHashMap<String, CompletableFuture<CallerIdentity>>()
        val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
        var token = 0L
        var threw = false
        try {
            scheduleSimScamCheckLookup(
                id = callId,
                sccNumber = number,
                sccLineKey = lineKey,
                sccConsented = true,
                capturedHandleId = "h1",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "US",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = identityFutures,
                captureGenerations = captureGenerations,
                nextCaptureToken = { ++token },
                memoKey = memoKey,
                resolveIdentity = { _ -> throw RuntimeException("synthetic identity failure") },
                isStillRingingNow = { true },
                currentBinding = { binding() },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
        } catch (t: Throwable) {
            threw = true
        }
        assertFalse("the arm itself must not throw on a failing identity lookup", threw)
        exec.shutdown()
        exec.awaitTermination(2, TimeUnit.SECONDS)
        Thread.sleep(200)
        assertEquals("failed identity path: zero GET (skip fails closed)", 0, transport.fires.get())
        assertTrue("no verdict delivered on failed identity path", capture.results.isEmpty())

        exec.shutdownNow()
    }

    @Test
    fun `sim failed transport is fail-open - no crash no suppression`() {
        val capture = Capture()
        val transport = ThrowingTransport()
        install(transport, { warnAll() }, capture)

        val exec = Executors.newSingleThreadExecutor()
        val identityFutures = ConcurrentHashMap<String, CompletableFuture<CallerIdentity>>()
        val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
        var token = 0L
        var threw = false
        try {
            scheduleSimScamCheckLookup(
                id = callId,
                sccNumber = number,
                sccLineKey = lineKey,
                sccConsented = true,
                capturedHandleId = "h1",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "US",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = identityFutures,
                captureGenerations = captureGenerations,
                nextCaptureToken = { ++token },
                memoKey = memoKey,
                resolveIdentity = { _ -> CallerIdentity.Unsaved },
                isStillRingingNow = { true },
                currentBinding = { binding() },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
        } catch (t: Throwable) {
            threw = true
        }
        assertFalse("arm must not throw (fail-open)", threw)
        await(5000) { transport.fires.get() > 0 || capture.unavailable.get() > 0 }
        assertTrue("transport was attempted", transport.fires.get() > 0)
        assertTrue("no verdict on failed transport", capture.results.isEmpty())
        exec.shutdownNow()
    }

    private fun arm(
        exec: java.util.concurrent.ExecutorService,
        lists: List<CallRule> = emptyList(),
        resolveIdentity: () -> CallerIdentity,
    ) {
        var token = 0L
        scheduleSimScamCheckLookup(
            id = callId,
            sccNumber = number,
            sccLineKey = lineKey,
            sccConsented = true,
            capturedHandleId = "h1",
            presentation = CallerPresentation.ALLOWED,
            homeCountry = "US",
            afterEmergencyCall = false,
            config = warnAll(),
            executor = exec,
            identityFutures = ConcurrentHashMap(),
            captureGenerations = ConcurrentHashMap(),
            nextCaptureToken = { ++token },
            memoKey = memoKey,
            resolveIdentity = { _ -> resolveIdentity() },
            spamLists = lists,
            isStillRingingNow = { true },
            currentBinding = { binding() },
            consentStillForCurrentLine = { true },
            stillRinging = { true },
        )
    }

    @Test
    fun `a listed caller never reaches the online transport`() {
        for (listed in listOf(false, true)) {
            val transport = RecheckingTransport()
            install(transport, { warnAll() }, Capture())
            val exec = Executors.newSingleThreadExecutor()
            try {
                val lists = if (listed) listOf(CallRule.spamList("sample")) else emptyList()
                val resolved = AtomicBoolean(false)
                arm(exec, lists = lists) {
                    resolved.set(true)
                    CallerIdentity.Unsaved
                }
                // Drain capture, then its completion on this same FIFO executor.
                repeat(2) { exec.submit {}.get(5, TimeUnit.SECONDS) }
                assertTrue(resolved.get())
                val expected = if (listed) 0 else 1
                assertEquals("queued, listed=$listed", expected, transport.asked.get())
                assertEquals("sent, listed=$listed", expected, transport.sent.get())
            } finally {
                exec.shutdownNow()
            }
        }
    }

    @Test
    fun `sim caller saved while the lookup is queued is not sent`() {
        for (savedMeanwhile in listOf(false, true)) {
            val queued = AtomicBoolean(false)
            val transport = RecheckingTransport(beforeRecheck = { queued.set(true) })
            install(transport, { warnAll() }, Capture())
            val exec = Executors.newSingleThreadExecutor()
            var token = 0L
            scheduleSimScamCheckLookup(
                id = callId,
                sccNumber = number,
                sccLineKey = lineKey,
                sccConsented = true,
                capturedHandleId = "h1",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "US",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = ConcurrentHashMap(),
                captureGenerations = ConcurrentHashMap(),
                nextCaptureToken = { ++token },
                memoKey = memoKey,
                resolveIdentity = { _ ->
                    if (savedMeanwhile && queued.get()) CallerIdentity.Saved("Tester") else CallerIdentity.Unsaved
                },
                isStillRingingNow = { true },
                currentBinding = { binding() },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
            )
            await(5000) { transport.asked.get() == 1 }
            assertEquals("saved meanwhile=$savedMeanwhile", if (savedMeanwhile) 0 else 1, transport.sent.get())
            exec.shutdownNow()
        }
    }

    @Test
    fun `last send gate rechecks live presentation and subscribed spam lists`() {
        data class Change(
            val presentation: CallerPresentation,
            val currentLists: List<CallRule>,
            val expectedSent: Int,
            val listReadFails: Boolean = false,
        )
        val cases = listOf(
            Change(CallerPresentation.ALLOWED, emptyList(), 1),
            // Same call id, handle, digits and line; only presentation changed.
            Change(CallerPresentation.WITHHELD, emptyList(), 0),
            Change(CallerPresentation.ALLOWED, listOf(CallRule.spamList("subscribed")), 0),
            Change(CallerPresentation.ALLOWED, emptyList(), 0, listReadFails = true),
        )
        for ((index, change) in cases.withIndex()) {
            var live = binding().copy(presentation = CallerPresentation.ALLOWED)
            var liveLists = emptyList<CallRule>()
            val transport = RecheckingTransport {
                live = live.copy(presentation = change.presentation)
                liveLists = change.currentLists
            }
            install(transport, { warnAll() }, Capture())
            val exec = Executors.newSingleThreadExecutor()
            var token = 0L
            scheduleSimScamCheckLookup(
                id = "$callId-$index",
                sccNumber = number,
                sccLineKey = lineKey,
                sccConsented = true,
                capturedHandleId = "h1",
                presentation = CallerPresentation.ALLOWED,
                homeCountry = "US",
                afterEmergencyCall = false,
                config = warnAll(),
                executor = exec,
                identityFutures = ConcurrentHashMap(),
                captureGenerations = ConcurrentHashMap(),
                nextCaptureToken = { ++token },
                memoKey = "$memoKey-$index",
                resolveIdentity = { _ -> CallerIdentity.Unsaved },
                isStillRingingNow = { true },
                currentBinding = { live },
                consentStillForCurrentLine = { true },
                stillRinging = { true },
                currentSpamLists = {
                    if (change.listReadFails) error("synthetic list read failure")
                    liveLists
                },
            )
            await(5000) { transport.asked.get() == 1 }
            assertEquals("case $index", change.expectedSent, transport.sent.get())
            exec.shutdownNow()
        }
    }

    @Test
    fun `sim consent off sends zero requests even while the call rings`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)

        val exec = Executors.newSingleThreadExecutor()
        val identityFutures = ConcurrentHashMap<String, CompletableFuture<CallerIdentity>>()
        val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
        var token = 0L
        scheduleSimScamCheckLookup(
            id = callId,
            sccNumber = number,
            sccLineKey = lineKey,
            sccConsented = false,
            capturedHandleId = "h1",
            presentation = CallerPresentation.ALLOWED,
            homeCountry = "US",
            afterEmergencyCall = false,
            config = offAll(),
            executor = exec,
            identityFutures = identityFutures,
            captureGenerations = captureGenerations,
            nextCaptureToken = { ++token },
            memoKey = memoKey,
            resolveIdentity = { _ -> CallerIdentity.Unsaved },
            isStillRingingNow = { true },
            currentBinding = { binding() },
            consentStillForCurrentLine = { false },
            stillRinging = { true },
        )
        Thread.sleep(200)
        assertEquals("consent off: zero requests even while the call rings", 0, transport.fires.get())
        assertTrue("consent off: no display", capture.results.isEmpty())
        exec.shutdownNow()
    }

    @Test
    fun `sim answered during async fetch discards before any start zero get no display`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)

        val execGate = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        exec.execute { execGate.await(5, TimeUnit.SECONDS) }
        val identityFutures = ConcurrentHashMap<String, CompletableFuture<CallerIdentity>>()
        val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
        var token = 0L
        scheduleSimScamCheckLookup(
            id = callId,
            sccNumber = number,
            sccLineKey = lineKey,
            sccConsented = true,
            capturedHandleId = "h1",
            presentation = CallerPresentation.ALLOWED,
            homeCountry = "US",
            afterEmergencyCall = false,
            config = warnAll(),
            executor = exec,
            identityFutures = identityFutures,
            captureGenerations = captureGenerations,
            nextCaptureToken = { ++token },
            memoKey = memoKey,
            resolveIdentity = { _ -> CallerIdentity.Unsaved },
            // answered: no longer ringing at completion time
            isStillRingingNow = { false },
            currentBinding = { binding() },
            consentStillForCurrentLine = { true },
            stillRinging = { false },
        )
        execGate.countDown()
        Thread.sleep(400)
        assertEquals("answered call: zero GET", 0, transport.fires.get())
        assertTrue("answered call: no display", capture.results.isEmpty())
        exec.shutdownNow()
    }

    @Test
    fun `sim consent revoked during async fetch cancels zero get after revoke no stale verdict`() {
        val capture = Capture()
        val transport = CountingTransport()
        install(transport, { warnAll() }, capture)

        val execGate = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        exec.execute { execGate.await(5, TimeUnit.SECONDS) }
        val identityFutures = ConcurrentHashMap<String, CompletableFuture<CallerIdentity>>()
        val captureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
        var token = 0L
        scheduleSimScamCheckLookup(
            id = callId,
            sccNumber = number,
            sccLineKey = lineKey,
            sccConsented = true,
            capturedHandleId = "h1",
            presentation = CallerPresentation.ALLOWED,
            homeCountry = "US",
            afterEmergencyCall = false,
            config = warnAll(),
            executor = exec,
            identityFutures = identityFutures,
            captureGenerations = captureGenerations,
            nextCaptureToken = { ++token },
            memoKey = memoKey,
            resolveIdentity = { _ -> CallerIdentity.Unsaved },
            isStillRingingNow = { true },
            currentBinding = { binding() },
            consentStillForCurrentLine = { false },
            stillRinging = { true },
        )
        execGate.countDown()
        Thread.sleep(400)
        assertEquals("revoked consent: zero GET after revoke", 0, transport.fires.get())
        assertTrue("revoked consent: no stale verdict display", capture.results.isEmpty())
        exec.shutdownNow()
    }
}
