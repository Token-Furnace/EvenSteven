package org.evensteven.phone.scamcheck

import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ES-PEI23 RACE-FOLD PRIVACY RACE pins (SIM-FOLD deferred completion race):
 * while a slow caller-identity capture is pending for the SAME call, a refine
 * handle (A enabled -> B disabled, or changed digits) must supersede the old
 * capture: the deferred completion re-resolves the CURRENT line+number
 * (handle/lineKey/digits match captured identity AND current consent of the
 * CURRENT line ENABLED); a disabled refined line or changed digits supersedes
 * the queued generation (bumped at the re-arm's new capture), old capture
 * discarded, ZERO transmission - no restart GET on stale A after B cancelled
 * consent (B OFF must not leave A stale live), no stale verdict. The
 * before-GET recheck binds current identity line+digits+generation+ringing+
 * consent live: any mismatch, no GET. The capture worker reads ownership only
 * through the confined ConcurrentHashMap mirror (never the unsynchronized main
 * HashMap callIds) - concurrent refine-during-capture must not CME. Made-up
 * numbers only (555 fiction range).
 */
class ScamCallCheckRaceFoldTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-racefold-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicReference<Throwable?>(null)
        private val ex = Executors.newSingleThreadExecutor { Thread(it, "race-gated").apply { isDaemon = true } }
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
                    onResponse(200, """{"phoneNumber":{"e164":"+12025550143","digits":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7},"links":{"canonical":"https://scamcallcheck.com/number/12025550143"}}""")
                } catch (t: Throwable) {
                    failures.set(t)
                    throw t
                } finally {
                    if (tasksFinished.incrementAndGet() == tasksStarted.get()) allTasksDone.countDown()
                }
            }
        }
    }

    private fun settle(t: Gated) {
        if (!t.allTasksDone.await(5, TimeUnit.SECONDS)) throw AssertionError("harness completion timeout")
        val failure = t.failures.get()
        if (failure != null) throw failure
    }

    private fun caller(number: String = "+12025550143"): ScamCallCheckCaller = ScamCallCheckCaller(
        number = number,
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

    // ---------- before-GET binding: refine A enabled -> B disabled mid-flight ----------

    @Test
    fun `refine disabled line mid-flight zero GET no verdict even though captured-A consent still on`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        val cap = Capture()
        ScamCallCheckLookups.listener = cap
        val refined = AtomicBoolean(false)
        try {
            ScamCallCheckLookups.start(
                "race-offline-1", caller(), warnAll(), lineKey = "sim:1",
                stillRinging = { !refined.get() }, // captured-A consent (sim:1) still ENABLED the whole time
            )
            transport.started.await(5, TimeUnit.SECONDS)
            refined.set(true) // refine handle A enabled -> B disabled mid-flight
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(0, cap.results.size) // no stale verdict
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("race-offline-1")
        }
    }

    // ---------- before-GET binding: changed digits mid-flight ----------

    @Test
    fun `changed digits mid-flight zero GET old digits discarded`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        val cap = Capture()
        ScamCallCheckLookups.listener = cap
        val digitsChanged = AtomicBoolean(false)
        try {
            ScamCallCheckLookups.start(
                "race-digits-1", caller(), warnAll(), lineKey = "sim:1",
                stillRinging = { !digitsChanged.get() }, // current digits no longer match the captured digits
            )
            transport.started.await(5, TimeUnit.SECONDS)
            digitsChanged.set(true) // refine changed the digits mid-flight
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(0, cap.results.size)
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("race-digits-1")
        }
    }

    // ---------- stale restart after B cancelled consent: zero GET ----------

    @Test
    fun `stale restart on A after B cancelled consent zero GET no verdict`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        val cap = Capture()
        ScamCallCheckLookups.listener = cap
        val bindingLost = AtomicBoolean(false)
        try {
            ScamCallCheckLookups.start(
                "race-stale-1", caller(), warnAll(), lineKey = "sim:1",
                stillRinging = { !bindingLost.get() },
            )
            transport.started.await(5, TimeUnit.SECONDS)
            ScamCallCheckLookups.endCall("race-stale-1") // B cancelled consent: queued A lookup cancelled
            bindingLost.set(true) // stale A identity: current binding no longer matches captured A
            // the old completion's restart on A must not transmit: recheck binds live, mismatch => no GET
            ScamCallCheckLookups.start(
                "race-stale-1", caller(), warnAll(), lineKey = "sim:1",
                stillRinging = { !bindingLost.get() },
            )
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(0, cap.results.size)
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("race-stale-1")
        }
    }

    // ---------- refine A->B both enabled same digits: exactly one GET B ----------

    @Test
    fun `refine A to B both enabled same digits exactly one GET B while still ringing consented`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        val cap = Capture()
        ScamCallCheckLookups.listener = cap
        val ringing = AtomicBoolean(true)
        try {
            ScamCallCheckLookups.start(
                "race-refine-1", caller(), warnAll(), lineKey = "sim:1",
                stillRinging = { ringing.get() },
            )
            transport.started.await(5, TimeUnit.SECONDS)
            // refine handle A -> B mid-flight, both lines enabled, same digits:
            // the gate upgrades in place to B, exactly one GET carries B
            ScamCallCheckLookups.start(
                "race-refine-1", caller(), warnAll(), lineKey = "sim:2",
                stillRinging = { ringing.get() },
            )
            assertEquals(setOf("sim:2"), ScamCallCheckLookups.startedIdentities("race-refine-1"))
            transport.gate.countDown()
            settle(transport)
            assertEquals(1, transport.gets.get()) // exactly one GET, as B
            assertEquals(1, cap.results.size)
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("race-refine-1")
        }
    }

    // ---------- state rule: not still ringing consented => no GET ----------

    @Test
    fun `state rule not still ringing consented zero GET`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        val cap = Capture()
        ScamCallCheckLookups.listener = cap
        val ringing = AtomicBoolean(true)
        try {
            ScamCallCheckLookups.start(
                "race-state-1", caller(), warnAll(), lineKey = "sim:1",
                stillRinging = { ringing.get() },
            )
            transport.started.await(5, TimeUnit.SECONDS)
            ringing.set(false) // answered mid-flight: state rule fails closed
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(0, cap.results.size)
        } finally {
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.listener = object : ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.endCall("race-state-1")
        }
    }

    // ---------- concurrent map stress: no CME crash ----------

    @Test
    fun `concurrent hammer start endCall reads no CME crash`() {
        ScamCallCheckLookups.testTransport = object : ScamCallCheckTransport {
            override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
                if (!recheck()) return
                onResponse(200, """{"risk":{"level":"none"}}""")
            }
        }
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = { warnAll() }
        val latch = CountDownLatch(1)
        val errors = AtomicInteger()
        val threads = mutableListOf<Thread>()
        repeat(8) { i ->
            threads.add(Thread {
                try {
                    latch.await()
                    repeat(50) { j ->
                        val id = "race-hammer-${i % 3}-$j"
                        ScamCallCheckLookups.start(id, caller(), warnAll(), lineKey = "sim:${i % 2 + 1}", stillRinging = { true })
                        ScamCallCheckLookups.startedIdentities(id)
                        ScamCallCheckLookups.endCall(id)
                    }
                } catch (t: Throwable) {
                    errors.incrementAndGet()
                }
            })
        }
        threads.forEach { it.start() }
        latch.countDown()
        threads.forEach { it.join(30_000) }
        assertEquals(0, errors.get())
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        listOf(0, 1, 2).forEach { k -> repeat(50) { j -> ScamCallCheckLookups.endCall("race-hammer-$k-$j") } }
    }

    // ---------- source pins: the capture worker reads ownership only through the mirror ----------

    @Test
    fun `capture worker never reads unsynchronized main callIds HashMap confined mirror only`() {
        val src = listOf(
            File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
            File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
        ).first { it.exists() }.readText()
        // ES958-RING: capture scheduling extracted to scheduleSimScamCheckLookup;
        // the worker mirror read now lives in the arm delegate lambda, while the
        // completion continuation itself must stay off the unsynchronized map.
        val armRegion = src.substringAfter("private fun armSimScamCheckLookup(")
            .substringBefore("private fun connectedElapsedStampFor(")
        val region = src.substringAfter("whenCompleteAsync")
            .substringBefore("/** Snapshot of the current SIM line binding")
        assertTrue("worker same-ownership read must use the confined mirror", armRegion.contains("sccOwnership[call] == id"))
        assertTrue("worker must not read the unsynchronized main HashMap callIds", !region.contains("callIds[call]"))
    }

    @Test
    fun `deferred completion re-resolves current line plus number before any start`() {
        val src = listOf(
            File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
            File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
        ).first { it.exists() }.readText()
        // ES958-RING: see above — binding re-resolve lives in the arm delegate
        // lambda; gate/order pins live in the schedule continuation.
        val armRegion = src.substringAfter("private fun armSimScamCheckLookup(")
            .substringBefore("private fun connectedElapsedStampFor(")
        val region = src.substringAfter("whenCompleteAsync")
            .substringBefore("/** Snapshot of the current SIM line binding")
        assertTrue("completion re-resolves the current binding", armRegion.contains("currentSimLineBinding(call)"))
        assertTrue("completion binds captured identity match", region.contains("bindingStill"))
        assertTrue("completion binds current consent of the CURRENT line", region.contains("consentStill"))
        assertTrue("completion binds the bumped capture generation", region.contains("generationStill"))
        val startAt = region.indexOf("ScamCallCheckLookups.start(")
        assertTrue("binding re-resolve precedes any start", region.indexOf("bindingStill") < startAt)
        assertTrue("current consent precedes any start", region.indexOf("consentStill") < startAt)
        assertTrue("capture generation precedes any start", region.indexOf("generationStill") < startAt)
        assertTrue("discard precedes any start (zero transmission before start)", region.indexOf("return@whenCompleteAsync") < startAt)
    }
}
