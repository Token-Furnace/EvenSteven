package org.evensteven.phone.scamcheck

import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckEngine
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ES-PEI23 ENGINE-REAL repair closures (queued / answer / revoke /
 * reused-generation wrong-line): the executor fetch rechecks generation +
 * consent + ringing + deadline immediately before the GET, so zero
 * transmission whenever any one fails while queued, and exactly one GET stays
 * eligible otherwise. Transport counts only; made-up numbers (555) throughout.
 */
class ScamCallCheckRepairTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-repair-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    /** Async transport: the fetch task blocks on [gate] before the recheck, so the test controls when "immediately before the GET" happens. */
    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicReference<Throwable?>(null)
        private val ex = Executors.newSingleThreadExecutor { Thread(it, "rep-gated").apply { isDaemon = true } }
        // Per-task completion accounting: the completion latch opens only once
        // every started fetch task has settled, so a cancelling task can never
        // free it while a second (ID-reuse) task is still running.
        private val tasksStarted = AtomicInteger()
        private val tasksFinished = AtomicInteger()
        val allTasksDone = CountDownLatch(1)
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            tasksStarted.incrementAndGet()
            ex.execute {
                try {
                    started.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                    if (!recheck()) { cancelled.incrementAndGet(); onResponse(-1, null); return@execute }
                    gets.incrementAndGet()
                    onResponse(200, """{"risk":{"level":"suspicious"},"community":{"reportCount":7},"links":{"canonical":"https://scamcallcheck.com/number/12025550143"}}""")
                } catch (t: Throwable) {
                    failures.set(t)
                    throw t
                } finally {
                    if (tasksFinished.incrementAndGet() == tasksStarted.get()) allTasksDone.countDown()
                }
            }
        }
    }

    private fun caller(): ScamCallCheckCaller = ScamCallCheckCaller(
        number = "+12025550143",
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<String>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(callId) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    private fun settle(t: Gated) {
        // Completion FIRST: await every started fetch task settling before any
        // assertion reads state; only then failures propagate (strictly
        // post-completion) so callback exceptions thrown during the await are
        // never lost to the pre-read swallow.
        if (!t.allTasksDone.await(5, TimeUnit.SECONDS)) throw AssertionError("harness completion timeout")
        val failure = t.failures.get()
        if (failure != null) throw failure
    }

    @Test
    fun `answered during queue zero transmission`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        try {
            val answered = AtomicBoolean(false)
            ScamCallCheckLookups.start("rep-answer-1", caller(), warnAll(), lineKey = "sim:1", stillRinging = { !answered.get() })
            transport.started.await(5, TimeUnit.SECONDS)
            answered.set(true) // the call was answered while the fetch was queued
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(1, transport.cancelled.get())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("rep-answer-1")
        }
    }

    @Test
    fun `revoked consent during queue zero transmission fail closed`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        try {
            ScamCallCheckLookups.start("rep-revoke-1", caller(), warnAll(), lineKey = "sim:1")
            transport.started.await(5, TimeUnit.SECONDS)
            ScamCallCheckLookups.ownerStore = { ScreeningConfig(enabled = true, actions = ScreeningActions()) }
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(1, transport.cancelled.get())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("rep-revoke-1")
        }
    }

    @Test
    fun `owner store throws during queue zero transmission fail closed`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        try {
            ScamCallCheckLookups.start("rep-throw-1", caller(), warnAll(), lineKey = "sim:1")
            transport.started.await(5, TimeUnit.SECONDS)
            ScamCallCheckLookups.ownerStore = { throw IllegalStateException("store down") }
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(1, transport.cancelled.get())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("rep-throw-1")
        }
    }

    @Test
    fun `ended during queue zero transmission reused generation newer survives exactly one get`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        try {
            ScamCallCheckLookups.start("rep-reuse-1", caller(), warnAll(), lineKey = "sim:1")
            transport.started.await(5, TimeUnit.SECONDS)
            ScamCallCheckLookups.endCall("rep-reuse-1")
            ScamCallCheckLookups.start("rep-reuse-1", caller(), warnAll(), lineKey = "sim:1")
            transport.gate.countDown()
            settle(transport)
            assertEquals(1, transport.gets.get())
            assertEquals(1, transport.cancelled.get())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("rep-reuse-1")
        }
    }

    @Test
    fun `bounded deadline passed while queued zero transmission before get`() {
        var now = 1_000_000L
        val transport = Gated()
        val engine = ScamCallCheckEngine(
            transport = transport,
            transmission = { true },
            clockMs = { now },
            timeoutMs = 100L,
            logCategory = {},
        )
        val cap = Capture()
        engine.startLookup("rep-dead-1", "12025550143", cap, { true })
        transport.started.await(5, TimeUnit.SECONDS)
        now += 500L // the bounded deadline passed while the fetch was queued
        transport.gate.countDown()
        settle(transport)
        assertEquals(0, transport.gets.get())
        assertEquals(1, transport.cancelled.get())
    }

    @Test
    fun `older callback cannot remove newer generation pending`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        try {
            ScamCallCheckLookups.start("rep-old-1", caller(), warnAll(), lineKey = "sim:1")
            ScamCallCheckLookups.endCall("rep-old-1")
            ScamCallCheckLookups.start("rep-old-1", caller(), warnAll(), lineKey = "sim:1")
            transport.gate.countDown()
            settle(transport)
            assertEquals(1, transport.gets.get())
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("rep-old-1")
        }
    }
}
