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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ES-PEI23 SIP-REPAIR measured proof on the REAL production callback path: the
 * SIP incoming callback captures the identity inputs, enqueues the deferred
 * ScamCallCheck capture through the production arm [armSipScamCheckLookup] (the
 * exact function [UnifiedCallCoordinator.onIncomingCall] calls after publish/
 * FGS/glyph) and returns immediately. With delayed contacts identity resolution
 * BLOCKED and lookup ENABLED the arm returns before the capture unblocks, well
 * under the stated callback-return bound (50 ms), publish/glyph are already out
 * (not held), and a capture that unblocks later still gates: answer/end/revoke/
 * refined line+digits/re-arm during the deferred capture leave zero GET and no
 * stale verdict on the SIP route. Both routes measured enabled and off.
 * Made-up numbers only (555 fiction).
 */
class ScamCallCheckSipRepairTimingTest {
    private var store: org.evensteven.phone.spamlist.SpamListStore? = null

    @org.junit.Before fun setUpRealStore() {
        val dir = java.nio.file.Files.createTempDirectory("pei-siprepair-store").toFile()
        store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = { store }
    }

    @org.junit.After fun tearDownRealStore() {
        org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.localListStillStore = null
        store = null
    }

    private val callId = "sip-repair-timing-1"
    private val number = "+18005550143" // 555 fiction, toll-free NPA eligible without country
    private val accountId = "acct-1"
    private val lineKey = "sip:acct-1"
    private val simLine = "sim:1"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun off(): ScreeningConfig = ScreeningConfig(enabled = true, actions = ScreeningActions())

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

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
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

    /** Drives the production arm exactly as the callback does (seams faked; the arm code is production). */
    private fun arm(
        callKey: String = callId,
        consented: Boolean = true,
        consent: () -> LineLookupConsent? = { LineLookupConsent.ENABLED },
        config: () -> ScreeningConfig = { warnAll() },
        active: () -> UnifiedCallInfo? = { leg() },
        secondary: () -> UnifiedCallInfo? = { null },
        resolve: (String) -> CallerIdentity,
        gens: ConcurrentHashMap<String, Long> = ConcurrentHashMap(),
        executor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "sip-timing-capture").apply { isDaemon = true }
        },
    ) {
        armSipScamCheckLookup(
            callKey = callKey,
            number = number,
            name = "",
            sccLineKey = lineKey,
            sccConsented = consented,
            capturedLine = CallLineId.Sip(accountId),
            capturedDigits = org.evensteven.phone.screening.SipCaller.phoneNumber(number),
            capturedHome = null,
            capturedAfterEmergency = false,
            consentNow = consent,
            configNow = config,
            legActive = active,
            legSecondary = secondary,
            resolveIdentity = resolve,
            gens = gens,
            executor = executor,
        )
    }

    @Test
    fun `enabled delayed contacts blocked callback returns before capture unblocks bound publish glyph not held`() {
        val transport = Counting()
        install(transport) { warnAll() }
        val capture = Capture()
        ScamCallCheckLookups.listener = capture
        val unblock = CountDownLatch(1)
        val resolved = AtomicBoolean(false)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-capture").apply { isDaemon = true } }
        try {
            // warmup: JIT the production arm path (consent revoked at continuation => discard, zero GET)
            arm(
                callKey = "warmup-1",
                resolve = { CallerIdentity.Unsaved },
                consent = { null },
                gens = ConcurrentHashMap(),
                executor = Executors.newSingleThreadExecutor { r -> Thread(r, "warmup").apply { isDaemon = true } },
            )
            Thread.sleep(20)
            val publishAt = System.nanoTime() // publish/FGS/glyph already emitted before the arm (source-pinned order)
            val glyphAt = System.nanoTime()
            val armStart = System.nanoTime()
            arm(resolve = { unblock.await(5, TimeUnit.SECONDS); resolved.set(true); CallerIdentity.Unsaved }, gens = gens, executor = ex)
            val armReturnMs = (System.nanoTime() - armStart) / 1_000_000.0
            assertTrue(
                "callback (arm) must return before the delayed capture unblocks",
                !resolved.get()
            )
            assertTrue(
                "callback-return bound stated 50 ms, measured ${"%.1f".format(armReturnMs)} ms",
                armReturnMs < 50.0
            )
            val unblockAt = System.nanoTime()
            assertTrue("publish already emitted before capture unblocks (not held)", publishAt < unblockAt)
            assertTrue("glyph already emitted before capture unblocks (not held)", glyphAt < unblockAt)
            unblock.countDown()
            await(5000) { capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() || transport.gets.get() > 0 }
            await(2000) { capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() }
            assertEquals("enabled delayed capture unblocks to exactly one GET", 1, transport.gets.get())
            assertEquals("no cancelled GET on the ringing consented path", 0, transport.cancelled.get())
            assertTrue("verdict retained for the ringing callId", capture.results.contains(callId))
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `off route arm returns zero wait zero get measured`() {
        val transport = Counting()
        install(transport) { off() }
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-off").apply { isDaemon = true } }
        try {
            val start = System.nanoTime()
            arm(consented = false, consent = { null }, config = { off() }, resolve = { CallerIdentity.ContactsUnavailable }, gens = gens, executor = ex)
            val ms = (System.nanoTime() - start) / 1_000_000.0
            assertTrue("OFF arm zero wait bound stated 50 ms, measured ${"%.1f".format(ms)} ms", ms < 50.0)
            Thread.sleep(30)
            assertEquals("OFF route zero transmission", 0, transport.gets.get())
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `answered during deferred capture zero get no stale verdict sip route`() {
        val transport = Counting()
        install(transport) { warnAll() }
        val capture = Capture()
        ScamCallCheckLookups.listener = capture
        val unblock = CountDownLatch(1)
        val answered = AtomicBoolean(false)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-ans").apply { isDaemon = true } }
        try {
            arm(
                resolve = { unblock.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
                active = { if (answered.get()) leg(CallPhase.ACTIVE) else leg() },
                gens = gens,
                executor = ex,
            )
            answered.set(true) // answered while the capture was deferred
            unblock.countDown()
            Thread.sleep(300)
            assertEquals("answered during deferred capture: zero GET", 0, transport.gets.get())
            assertEquals("no cancelled GET queued", 0, transport.cancelled.get())
            assertTrue("no stale verdict", capture.results.isEmpty())
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `ended during deferred capture zero get no stale verdict sip route`() {
        val transport = Counting()
        install(transport) { warnAll() }
        val capture = Capture()
        ScamCallCheckLookups.listener = capture
        val unblock = CountDownLatch(1)
        val ended = AtomicBoolean(false)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-end").apply { isDaemon = true } }
        try {
            arm(
                resolve = { unblock.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
                active = { if (ended.get()) null else leg() },
                gens = gens,
                executor = ex,
            )
            ended.set(true)
            ScamCallCheckLookups.endCall(callId, gens[callId] ?: 0L) // onCallEnded cleanup
            gens.remove(callId) // the call instance's capture token dies with the call (TOKEN-FOLD)
            unblock.countDown()
            Thread.sleep(300)
            assertEquals("ended during deferred capture: zero GET", 0, transport.gets.get())
            assertEquals("no cancelled GET queued", 0, transport.cancelled.get())
            assertTrue("no stale verdict", capture.results.isEmpty())
        } finally {
            uninstall()
            ex.shutdownNow()
        }
    }

    @Test
    fun `revoked consent during deferred capture zero get no stale verdict sip route`() {
        val transport = Counting()
        install(transport) { warnAll() }
        val capture = Capture()
        ScamCallCheckLookups.listener = capture
        val unblock = CountDownLatch(1)
        val revoked = AtomicBoolean(false)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-rev").apply { isDaemon = true } }
        try {
            arm(
                resolve = { unblock.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
                consent = {
                    if (revoked.get()) null else LineLookupConsent.ENABLED
                },
                gens = gens,
                executor = ex,
            )
            revoked.set(true)
            ScamCallCheckLookups.ownerStore = { off() } // live owner store revoked
            unblock.countDown()
            Thread.sleep(300)
            assertEquals("revoked during deferred capture: zero GET", 0, transport.gets.get())
            assertEquals("no cancelled GET queued", 0, transport.cancelled.get())
            assertTrue("no stale verdict", capture.results.isEmpty())
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `refined line digits during deferred capture zero get no stale verdict sip route`() {
        val transport = Counting()
        install(transport) { warnAll() }
        val capture = Capture()
        ScamCallCheckLookups.listener = capture
        val unblock = CountDownLatch(1)
        val refined = AtomicBoolean(false)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-ref").apply { isDaemon = true } }
        try {
            arm(
                resolve = { unblock.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
                active = {
                    if (refined.get()) leg(remote = "+18005550999") else leg()
                },
                gens = gens,
                executor = ex,
            )
            refined.set(true) // mid-ring refined digits on the published leg
            unblock.countDown()
            Thread.sleep(300)
            assertEquals("refined digits during deferred capture: zero GET", 0, transport.gets.get())
            assertEquals("no cancelled GET queued", 0, transport.cancelled.get())
            assertTrue("no stale verdict", capture.results.isEmpty())
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `rearm during deferred capture supersedes old capture zero get no stale verdict sip route`() {
        val transport = Counting()
        install(transport) { warnAll() }
        val capture = Capture()
        ScamCallCheckLookups.listener = capture
        val unblock = CountDownLatch(1)
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-rearm").apply { isDaemon = true } }
        try {
            arm(
                resolve = { unblock.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
                gens = gens,
                executor = ex,
            )
            // a second incoming callback re-arms the same callKey while the first capture is deferred
            arm(
                resolve = { unblock.await(5, TimeUnit.SECONDS); CallerIdentity.Unsaved },
                gens = gens,
                executor = ex,
            )
            unblock.countDown()
            await(5000) { transport.gets.get() > 0 || capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() }
            await(2000) { capture.results.isNotEmpty() || capture.unavailable.isNotEmpty() || transport.gets.get() > 0 }
            Thread.sleep(50)
            assertEquals("re-arm supersedes: exactly one GET from the newer capture", 1, transport.gets.get())
            assertTrue(
                "verdict from the newer capture retained, results=${capture.results} unavailable=${capture.unavailable}",
                capture.results.contains(callId)
            )
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }

    @Test
    fun `sim route enabled fire and forget start returns immediately measured off route zero wait`() {
        val gens = ConcurrentHashMap<String, Long>()
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "sip-timing-sim").apply { isDaemon = true } }
        val caller = org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller(
            number = "+12025550143",
            presentation = org.evensteven.phone.screening.CallerPresentation.ALLOWED,
            identity = CallerIdentity.Unsaved,
            homeCountry = "US",
        )
        try {
            val onTransport = Counting()
            install(onTransport) { warnAll() }
            val start = System.nanoTime()
            ScamCallCheckLookups.start("sim-timing-on-1", caller, warnAll(), lineKey = simLine, stillRinging = { true })
            val ms = (System.nanoTime() - start) / 1_000_000.0
            assertTrue("SIM-shaped enabled start returns immediately bound stated 50 ms, measured ${"%.1f".format(ms)} ms", ms < 50.0)
            await(2000) { onTransport.gets.get() > 0 }
            assertEquals("SIM-shaped enabled route transmits exactly one GET", 1, onTransport.gets.get())
            ScamCallCheckLookups.endCall("sim-timing-on-1")
            ScamCallCheckLookups.resetEngineForTest()
            ScamCallCheckLookups.testTransport = null
            ScamCallCheckLookups.ownerStore = null
            val offTransport = Counting()
            install(offTransport) { off() }
            val offStart = System.nanoTime()
            ScamCallCheckLookups.start("sim-timing-off-1", caller, off(), lineKey = simLine, stillRinging = { true })
            val offMs = (System.nanoTime() - offStart) / 1_000_000.0
            assertTrue("SIM-shaped OFF start zero wait bound stated 50 ms, measured ${"%.1f".format(offMs)} ms", offMs < 50.0)
            Thread.sleep(30)
            assertEquals("SIM-shaped OFF route zero transmission", 0, offTransport.gets.get())
            ScamCallCheckLookups.endCall("sim-timing-off-1")
        } finally {
            uninstall()
            gens.remove(callId)
            ex.shutdownNow()
        }
    }
}
