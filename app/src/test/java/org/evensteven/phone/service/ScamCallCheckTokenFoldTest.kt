package org.evensteven.phone.service

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 TOKEN-FOLD privacy race proof: the SIP capture token is a true
 * lifetime token per capture (monotonic global sequence, never reset, never
 * reused per key), so an ENDED call's delayed capture that completes after a
 * NEW same-number call (same key/line/digits) started can never dispatch or
 * display against the new call instance - zero transmission from the old
 * capture - and old and new call each own their lookup exactly once. The
 * repeat cycle runs the same-number sequential-call chain three times,
 * protected throughout. Made-up numbers only (555 fiction).
 */
class ScamCallCheckTokenFoldTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-tokenfold-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    private val callId = "sip-tokenfold-1"
    private val number = "+18005550143" // 555 fiction, toll-free NPA eligible without country
    private val accountId = "acct-1"
    private val lineKey = "sip:acct-1"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun leg(phase: CallPhase = CallPhase.INCOMING, remote: String = number): UnifiedCallInfo =
        UnifiedCallInfo(
            callId = callId,
            transportType = CallTransportType.SIP,
            lineId = CallLineId.Sip(accountId),
            lineLabel = "Lab SIP",
            remoteNumber = remote,
            remoteName = "remote",
            isIncoming = true,
            phase = phase,
        )

    private class Counting : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            if (!recheck()) { cancelled.incrementAndGet(); onResponse(-1, null); return }
            gets.incrementAndGet()
            onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<String>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(callId) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing harness timeout after ${ms}ms")
            Thread.sleep(5)
        }
    }

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig, capture: Capture) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
        ScamCallCheckLookups.listener = capture
    }

    private fun uninstall() {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall(callId)
    }

    /** Drives the production arm exactly as the incoming callback does for one call instance. */
    private fun armInstance(
        gens: ConcurrentHashMap<String, Long>,
        executor: java.util.concurrent.ExecutorService,
        resolve: (String) -> CallerIdentity,
    ) {
        armSipScamCheckLookup(
            callKey = callId,
            number = number,
            name = "",
            sccLineKey = lineKey,
            sccConsented = true,
            capturedLine = CallLineId.Sip(accountId),
            capturedDigits = org.evensteven.phone.screening.SipCaller.phoneNumber(number),
            capturedHome = null,
            capturedAfterEmergency = false,
            consentNow = { LineLookupConsent.ENABLED },
            configNow = { warnAll() },
            legActive = { leg() },
            legSecondary = { null },
            resolveIdentity = resolve,
            gens = gens,
            executor = executor,
        )
    }

    @Test
    fun `ended call delayed capture same key line digits completes after new same number call started no dispatch no display zero transport`() {
        val transport = Counting()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "tok-fold-a").apply { isDaemon = true } }
        try {
            val unblockOld = CountDownLatch(1)
            val unblockNew = CountDownLatch(1)
            val oldDone = AtomicInteger(0)
            // call instance A (same number/line/digits, same call key): armed, capture deferred;
            // A's own contacts resolution says Saved (its own lookup would skip) - it must never dispatch
            armInstance(
                gens, ex,
                resolve = { unblockOld.await(5, TimeUnit.SECONDS); oldDone.incrementAndGet(); CallerIdentity.Saved("old") },
            )
            // A ends before its capture completes: onCallEnded cleanup (lookups endCall + gens removal)
            ScamCallCheckLookups.endCall(callId, gens[callId] ?: 0L)
            gens.remove(callId)
            // NEW same-number call instance B reuses the same key/line/digits and starts while A's capture is still deferred
            armInstance(
                gens, ex,
                resolve = { unblockNew.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
            )
            // A's delayed capture completes AFTER the new call started
            unblockOld.countDown()
            await(3000) { oldDone.get() > 0 }
            Thread.sleep(200)
            assertEquals("ended call's delayed capture must not dispatch: zero GET from it", 0, transport.gets.get())
            assertEquals("no cancelled GET queued by the old capture", 0, transport.cancelled.get())
            assertTrue("ended call's delayed capture must not display", capture.results.isEmpty())
            assertTrue("no spurious unavailable from the old capture", capture.unavailable.isEmpty())
            // the new call instance's own capture completes while its call still rings: own lookup exactly once
            unblockNew.countDown()
            await(5000) { transport.gets.get() > 0 || capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() }
            await(2000) { capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() }
            Thread.sleep(100)
            assertEquals("new call instance owns exactly one GET", 1, transport.gets.get())
            assertEquals("no cancelled GET", 0, transport.cancelled.get())
            assertEquals("new call instance owns exactly one display", listOf(callId), capture.results)
            assertTrue("no unavailable", capture.unavailable.isEmpty())
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `repeat cycle x3 same number sequential calls protected old new call own lookup exactly once`() {
        for (cycle in 1..3) {
            val transport = Counting()
            val capture = Capture()
            install(transport, { warnAll() }, capture)
            val gens = ConcurrentHashMap<String, Long>()
            val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "tok-fold-c$cycle").apply { isDaemon = true } }
            try {
                val latch1 = CountDownLatch(1)
                val latch2 = CountDownLatch(1)
                val latch3 = CountDownLatch(1)
                val done1 = AtomicInteger(0)
                val done2 = AtomicInteger(0)
                // same number sequential calls: c1 armed and deferred (own lookup would skip: Saved)
                armInstance(gens, ex, { latch1.await(5, TimeUnit.SECONDS); done1.incrementAndGet(); CallerIdentity.Saved("old") })
                // c1 ended before its capture completes
                ScamCallCheckLookups.endCall(callId, gens[callId] ?: 0L)
                gens.remove(callId)
                // c2 (same number) started while c1's capture still deferred
                armInstance(gens, ex, { latch2.await(5, TimeUnit.SECONDS); done2.incrementAndGet(); CallerIdentity.Saved("old") })
                // c1's delayed capture completes after c2 started: discarded, zero contribution
                latch1.countDown()
                await(3000) { done1.get() > 0 }
                Thread.sleep(150)
                assertEquals("cycle $cycle: old capture zero GET", 0, transport.gets.get())
                assertTrue("cycle $cycle: old capture no display", capture.results.isEmpty())
                // c2 ended before its capture completes; c3 (same number) started while c2's capture still deferred
                ScamCallCheckLookups.endCall(callId, gens[callId] ?: 0L)
                gens.remove(callId)
                armInstance(gens, ex, { latch3.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved })
                latch2.countDown()
                await(3000) { done2.get() > 0 }
                Thread.sleep(150)
                assertEquals("cycle $cycle: second old capture zero GET", 0, transport.gets.get())
                assertTrue("cycle $cycle: second old capture no display", capture.results.isEmpty())
                // c3 still rings: its own capture completes to exactly one lookup
                latch3.countDown()
                await(5000) { transport.gets.get() > 0 || capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() }
                await(2000) { capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() }
                Thread.sleep(100)
                assertEquals("cycle $cycle: new call owns exactly one GET", 1, transport.gets.get())
                assertEquals("cycle $cycle: new call owns exactly one display", listOf(callId), capture.results)
                assertTrue("cycle $cycle: no unavailable", capture.unavailable.isEmpty())
                ScamCallCheckLookups.endCall(callId, gens[callId] ?: 0L)
            } finally {
                uninstall()
                gens.remove(callId)
                ex.shutdownNow()
            }
        }
    }

    @Test
    fun `opposite privacy case delayed old Unsaved eligible capture ended call reused key line digits new Saved protected caller zero GET no display after full drain`() {
        val transport = Counting()
        val capture = Capture()
        install(transport, { warnAll() }, capture)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "tok-fold-opp").apply { isDaemon = true } }
        try {
            val unblockOld = CountDownLatch(1)
            val oldResolved = AtomicInteger(0)
            // call instance A (same number/line/digits, same call key): armed, capture deferred;
            // A's own contacts resolution says Unsaved ELIGIBLE - its own lookup would run if it ever dispatched
            armInstance(
                gens, ex,
                resolve = { unblockOld.await(5, TimeUnit.SECONDS); oldResolved.incrementAndGet(); CallerIdentity.Unsaved },
            )
            // A ends before its capture completes: onCallEnded cleanup (lookups endCall + gens removal)
            ScamCallCheckLookups.endCall(callId, gens[callId] ?: 0L)
            gens.remove(callId)
            // NEW same-number call instance B reuses the same key/line/digits while A's capture is still deferred;
            // B is a Saved protected caller: its own lookup must skip, and A's stale capture must never dispatch or display against B
            armInstance(
                gens, ex,
                resolve = { CallerIdentity.Saved("new") },
            )
            // A's delayed capture completes AFTER the new call started
            unblockOld.countDown()
            await(3000) { oldResolved.get() > 0 }
            // full drain latch-awaited: the old capture's continuation and the new call's own capture drain before any outcome assertion (no sleeps-only)
            val m1 = CountDownLatch(1)
            val m2 = CountDownLatch(1)
            ex.submit { m1.countDown() }
            assertTrue("drain marker 1 must run", m1.await(5, TimeUnit.SECONDS))
            ex.submit { m2.countDown() }
            assertTrue("drain marker 2 must run after every capture continuation", m2.await(5, TimeUnit.SECONDS))
            assertEquals("ended call's delayed eligible Unsaved capture must not dispatch: zero GET from it", 0, transport.gets.get())
            assertEquals("no cancelled GET queued by the old capture", 0, transport.cancelled.get())
            assertTrue("ended call's delayed capture must not display against the new Saved protected caller", capture.results.isEmpty())
            assertTrue("no spurious unavailable from the old capture", capture.unavailable.isEmpty())
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }
}
