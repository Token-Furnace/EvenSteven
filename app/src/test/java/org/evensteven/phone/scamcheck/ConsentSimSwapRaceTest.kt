package org.evensteven.phone.scamcheck

import org.evensteven.phone.scamcallcheck.ScamCallCheckLineConsent
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * ES-PEI23 obs4 repair: SIM swap revocation races keep consent on its own line
 * and never transfer it across SIMs through the physical slot. Made-up 555
 * numbers only.
 */
class ConsentSimSwapRaceTest {

    private class Gated : ScamCallCheckTransport {
        val gets = AtomicInteger()
        val cancelled = AtomicInteger()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failures = AtomicReference<Throwable?>(null)
        private val ex = Executors.newSingleThreadExecutor { Thread(it, "swap-gated").apply { isDaemon = true } }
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

    private fun realReadyStore(): org.evensteven.phone.spamlist.SpamListStore {
        val dir = java.nio.file.Files.createTempDirectory("obs4-swap-race-store").toFile()
        val store = org.evensteven.phone.spamlist.SpamListStore(
            dir,
            { throw java.io.IOException("no network in test") },
            { System.currentTimeMillis() },
        )
        store.load()
        return store
    }

    private fun caller(number: String = "+12025550143"): ScamCallCheckCaller = ScamCallCheckCaller(
        number = number,
        presentation = CallerPresentation.ALLOWED,
        identity = CallerIdentity.Unsaved,
        homeCountry = "US",
    )

    private fun configOf(actions: ScreeningActions): ScreeningConfig =
        ScreeningConfig(enabled = true, actions = actions)

    private fun actionsWith(lines: Map<String, CallAction>, all: CallAction? = null): ScreeningActions {
        var a = ScreeningActions()
        all?.let { a = a.with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), it) }
        lines.forEach { (line, action) -> a = a.with(line, CallRule.lookup("scamcallcheck"), action) }
        return a
    }

    // A legacy slot cell Warn must never arm a lookup for whichever SIM sits in
    // the slot after a swap.
    @Test fun `legacy slot cell never arms the swapped-in SIM lookup`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        val store = realReadyStore()
        ScamCallCheckLookups.localListStillStore = { store }
        val slotCellOnly = configOf(actionsWith(mapOf("sim-slot:0" to CallAction.WARN), all = CallAction.OFF))
        ScamCallCheckLookups.ownerStore = { slotCellOnly }
        try {
            // SIM B (handle hB) now sits in slot 0 after the swap; its consent
            // line is sim-handle:hB and the slot cell belongs to nobody.
            assertTrue(ScamCallCheckLineConsent.forLine("sim-handle:hB", slotCellOnly) == null)
            ScamCallCheckLookups.start("swap-slot-1", caller(), slotCellOnly, lineKey = "sim-handle:hB", stillRinging = { true })
            assertEquals(0, transport.gets.get())
            assertEquals(0, transport.cancelled.get())
        } finally {
            ScamCallCheckLookups.localListStillStore = null
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("swap-slot-1")
        }
    }

    // Swap mid-flight: the call's line identity moves A -> B while the old
    // capture is queued; the still-ringing gate sees the swap and the lookup
    // must cancel - zero GET - even though the old line's consent cell is still
    // Warn and a legacy slot cell Warn sits on the shared slot.
    @Test fun `swap mid-flight cancels the queued lookup zero GET no cross-line verdict`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        val store = realReadyStore()
        ScamCallCheckLookups.localListStillStore = { store }
        val aWarn = configOf(actionsWith(mapOf("sim-handle:hA" to CallAction.WARN, "sim-slot:0" to CallAction.WARN), all = CallAction.OFF))
        ScamCallCheckLookups.ownerStore = { aWarn }
        val swapped = AtomicBoolean(false)
        try {
            ScamCallCheckLookups.start(
                "swap-mid-1", caller(), aWarn, lineKey = "sim-handle:hA",
                stillRinging = { !swapped.get() },
            )
            transport.started.await(5, TimeUnit.SECONDS)
            swapped.set(true) // SIMs swapped mid-ring: line identity A -> B
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(1, transport.cancelled.get())
        } finally {
            ScamCallCheckLookups.localListStillStore = null
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("swap-mid-1")
        }
    }

    // Revocation race on the swapped-in SIM must not leak consent across: B's
    // revocation never touches A, and A keeps sending through its own cell.
    @Test fun `revocation race keeps lines isolated under the shared slot cell`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        val store = realReadyStore()
        ScamCallCheckLookups.localListStillStore = { store }
        val both = configOf(actionsWith(mapOf("sim-handle:hA" to CallAction.WARN, "sim-handle:hB" to CallAction.WARN, "sim-slot:0" to CallAction.WARN), all = CallAction.OFF))
        ScamCallCheckLookups.ownerStore = { both }
        try {
            ScamCallCheckLookups.start("swap-race-1", caller(), both, lineKey = "sim-handle:hA", stillRinging = { true })
            transport.started.await(5, TimeUnit.SECONDS)
            // revoke B only: A must keep sending through its own cell
            val revokedB = configOf(actionsWith(mapOf("sim-handle:hA" to CallAction.WARN, "sim-handle:hB" to CallAction.OFF, "sim-slot:0" to CallAction.WARN), all = CallAction.OFF))
            ScamCallCheckLookups.ownerStore = { revokedB }
            transport.gate.countDown()
            settle(transport)
            assertEquals(1, transport.gets.get())
            assertEquals(0, transport.cancelled.get())
            assertTrue(ScamCallCheckLineConsent.forLine("sim-handle:hB", revokedB) == null)
        } finally {
            ScamCallCheckLookups.localListStillStore = null
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("swap-race-1")
        }
    }

    // Revoking the SAME line mid-race: zero GET, the queued lookup cancels
    // before any transmission, and no verdict resurfaces for the line.
    @Test fun `same-line revocation mid-race zero GET no verdict`() {
        val transport = Gated()
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        val store = realReadyStore()
        ScamCallCheckLookups.localListStillStore = { store }
        val aWarn = configOf(actionsWith(mapOf("sim-handle:hA" to CallAction.WARN, "sim-slot:0" to CallAction.WARN), all = CallAction.OFF))
        ScamCallCheckLookups.ownerStore = { aWarn }
        val results = mutableListOf<String>()
        val unavailable = mutableListOf<String>()
        ScamCallCheckLookups.listener = object : org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup) { results.add(callId) }
            override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
        }
        try {
            ScamCallCheckLookups.start("swap-same-1", caller(), aWarn, lineKey = "sim-handle:hA", stillRinging = { true })
            transport.started.await(5, TimeUnit.SECONDS)
            // revoke A itself mid-race: the same line's consent dies before the GET
            val revokedA = configOf(actionsWith(mapOf("sim-slot:0" to CallAction.WARN), all = CallAction.OFF))
            ScamCallCheckLookups.ownerStore = { revokedA }
            transport.gate.countDown()
            settle(transport)
            assertEquals(0, transport.gets.get())
            assertEquals(1, transport.cancelled.get())
            assertEquals(0, results.size) // no stale verdict resurfaces
        } finally {
            ScamCallCheckLookups.localListStillStore = null
            ScamCallCheckLookups.listener = object : org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener {
                override fun onLookupResult(callId: String, lookup: org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup) = Unit
                override fun onLookupUnavailable(callId: String) = Unit
            }
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            ScamCallCheckLookups.endCall("swap-same-1")
        }
    }
}
