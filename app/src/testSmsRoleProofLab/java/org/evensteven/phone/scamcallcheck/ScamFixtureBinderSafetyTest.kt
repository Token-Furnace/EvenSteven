package org.evensteven.phone.scamcallcheck

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE safety pins (proof-variant test source
 * set ONLY): the fail-closed startup contract of [ScamFixtureInitProvider] /
 * [ScamFixtureBinder] before any live Hands resumption.
 *
 * Failure modes proven positively: init-throw (startup failure kills loudly
 * AND the fail-closed zero transport is bound BEFORE the throw - testTransport
 * NEVER null, NEVER the production REAL HTTP fallback), malformed flag,
 * cleared disarm, missing flag; zero external egress on consent-on synthetic
 * legs; zero unearned verdicts in every OFF-equivalent window.
 *
 * Synthetic only: made-up 555-fiction numbers, no real contacts/telecom, no
 * network. Eligible fixtures only.
 */
class ScamFixtureBinderSafetyTest {

    private val lineKey = "sip:acct-fixture-safety"
    private val numberA = "+18005550161"

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun eligibleCaller(number: String): ScamCallCheckCaller =
        ScamCallCheckCaller(number = number, identity = CallerIdentity.Unsaved, homeCountry = "US")

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = AtomicInteger(0)
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.incrementAndGet() }
    }

    private fun realReadyStore(): org.evensteven.phone.spamlist.SpamListStore {
        val dir = java.nio.file.Files.createTempDirectory("pei-safety-store").toFile()
        val store = org.evensteven.phone.spamlist.SpamListStore(
            dir, { throw java.io.IOException("no network in test") }, { System.currentTimeMillis() },
        ).apply { load() }
        return store
    }

    private fun resetSeams() {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.localListStillStore = null
        ScamCallCheckLookups.listener = object : ScamCallCheckListener {
            override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) = Unit
            override fun onLookupUnavailable(callId: String) = Unit
        }
        ScamCallCheckLookups.endCall("safety-leg-1")
        ScamCallCheckLookups.endCall("safety-leg-2")
    }

    @After
    fun tearDown() { resetSeams() }

    private fun await(ms: Long, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timing timeout")
            Thread.sleep(5)
        }
    }

    private fun settleLateVerdicts() { Thread.sleep(400) }

    // ---------- missing flag ----------

    @Test
    fun missingFlagBindsZeroTransportNeverRealHttpNeverDefaultArmed() {
        val dir = File("/var/tmp/opencode/safety-missing-${System.nanoTime()}").apply { mkdirs() }
        try {
            val line = ScamFixtureBinder.bindAtStartup(dir)
            assertTrue(line.contains("arm_flag_absent=true"))
            assertTrue(line.contains("off_equivalent=true"))
            assertTrue(line.contains("never_default_armed=true"))
            assertTrue(line.contains("no_synthetic_verdicts=true"))
            val bound = ScamCallCheckLookups.testTransport
            assertNotNull("testTransport NEVER null after startup bind", bound)
            assertTrue("fail-closed zero transport bound, not REAL HTTP fallback", bound is ZeroOfflineTransport)
            assertFalse("no OfflineScamTransport armed by default", bound is OfflineScamTransport)
        } finally { resetSeams() }
    }

    @Test
    fun missingFlagConsentOnLegZeroUnearnedVerdictZeroExternal() {
        val dir = File("/var/tmp/opencode/safety-missingleg-${System.nanoTime()}").apply { mkdirs() }
        try {
            ScamFixtureBinder.bindAtStartup(dir)
            val bound = ScamCallCheckLookups.testTransport as ZeroOfflineTransport
            val capture = Capture()
            ScamCallCheckLookups.ownerStore = { warnAll() }
            ScamCallCheckLookups.localListStillStore = { realReadyStore() }
            ScamCallCheckLookups.listener = capture
            ScamCallCheckLookups.start("safety-leg-1", eligibleCaller(numberA), warnAll(), lineKey = lineKey)
            await(10000) { capture.unavailable.get() > 0 }
            settleLateVerdicts()
            assertTrue("OFF-equivalent window: no verdict delivered", capture.results.isEmpty())
            assertTrue("unavailable fail-closed surfaced", capture.unavailable.get() > 0)
            assertEquals("zero GETs leave through zero transport", 1, bound.zeroGets.get())
            assertEquals("zero unearned verdicts", 0, capture.results.size)
        } finally { resetSeams() }
    }

    // ---------- corrupt / malformed / unreadable flag ----------

    private fun corruptCases(): List<Pair<String, String>> = listOf(
        "empty file" to "",
        "truncated json" to """{"mode":"verdict","delay_ms":0,"code":200,"risk":"suspicious""",
        "missing mode" to """{"delay_ms":0,"code":200,"risk":"suspicious","report_count":3}""",
        "unknown mode" to """{"mode":"hack","delay_ms":0,"code":200,"risk":"suspicious","report_count":3}""",
        "missing risk" to """{"mode":"verdict","delay_ms":0,"code":200,"report_count":3}""",
        "blank risk" to """{"mode":"verdict","delay_ms":0,"code":200,"risk":"","report_count":3}""",
        "missing count" to """{"mode":"verdict","delay_ms":0,"code":200,"risk":"suspicious"}""",
        "negative count" to """{"mode":"verdict","delay_ms":0,"code":200,"risk":"suspicious","report_count":-3}""",
        "count over range" to """{"mode":"verdict","delay_ms":0,"code":200,"risk":"suspicious","report_count":5000}""",
        "negative delay" to """{"mode":"verdict","delay_ms":-5,"code":200,"risk":"suspicious","report_count":3}""",
        "delay over cap" to """{"mode":"verdict","delay_ms":99999,"code":200,"risk":"suspicious","report_count":3}""",
        "mode not string" to """{"mode":7,"delay_ms":0,"code":200,"risk":"suspicious","report_count":3}""",
        "garbage" to "not-json-at-all",
    )

    @Test
    fun corruptFlagOffEquivalentNoSyntheticVerdictsNeverDefaultArmed() {
        val dir = File("/var/tmp/opencode/safety-corrupt-${System.nanoTime()}").apply { mkdirs() }
        try {
            corruptCases().forEach { (name, content) ->
                File(dir, ScamFixtureBinder.ARM_FLAG_FILE).writeText(content)
                val line = ScamFixtureBinder.bindAtStartup(dir)
                assertTrue("case $name OFF-equivalent", line.contains("off_equivalent=true"))
                assertTrue("case $name never default armed", line.contains("never_default_armed=true"))
                assertTrue("case $name no synthetic verdicts", line.contains("no_synthetic_verdicts=true"))
                val bound = ScamCallCheckLookups.testTransport
                assertNotNull("case $name bound never null", bound)
                assertTrue("case $name zero transport", bound is ZeroOfflineTransport)
                assertFalse("case $name no OfflineScamTransport armed", bound is OfflineScamTransport)
                resetSeams()
            }
        } finally { resetSeams() }
    }

    @Test
    fun corruptFlagConsentOnLegZeroUnearnedVerdictZeroExternal() {
        val dir = File("/var/tmp/opencode/safety-corruptleg-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(dir, ScamFixtureBinder.ARM_FLAG_FILE).writeText("""{"mode":"verdict","delay_ms":0,"code":200}""")
            ScamFixtureBinder.bindAtStartup(dir)
            val bound = ScamCallCheckLookups.testTransport
            assertTrue("corrupt flag stays OFF-equivalent zero", bound is ZeroOfflineTransport)
            val capture = Capture()
            ScamCallCheckLookups.ownerStore = { warnAll() }
            ScamCallCheckLookups.localListStillStore = { realReadyStore() }
            ScamCallCheckLookups.listener = capture
            ScamCallCheckLookups.start("safety-leg-2", eligibleCaller(numberA), warnAll(), lineKey = lineKey)
            await(10000) { capture.unavailable.get() > 0 }
            settleLateVerdicts()
            assertTrue("corrupt window: no unearned verdict", capture.results.isEmpty())
            assertEquals("zero unearned positive", 0, capture.results.size)
        } finally { resetSeams() }
    }

    // ---------- valid flag restart-persistent re-arm ----------

    @Test
    fun wellFormedFlagRearmsOfflineTransportRestartPersistentFiveValues() {
        val dir = File("/var/tmp/opencode/safety-arm-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(dir, ScamFixtureBinder.ARM_FLAG_FILE).writeText(
                """{"mode":"verdict","delay_ms":250,"code":200,"risk":"suspicious","report_count":7}"""
            )
            val line = ScamFixtureBinder.bindAtStartup(dir)
            assertTrue(line.contains("armed=true"))
            assertTrue(line.contains("restart_rearm=true"))
            assertTrue(line.contains("delay_ms=250"))
            val bound = ScamCallCheckLookups.testTransport
            assertTrue("OfflineScamTransport re-armed restart-persistent", bound is OfflineScamTransport)
            val t = bound as OfflineScamTransport
            val capture = Capture()
            ScamCallCheckLookups.ownerStore = { warnAll() }
            ScamCallCheckLookups.localListStillStore = { realReadyStore() }
            ScamCallCheckLookups.listener = capture
            ScamCallCheckLookups.start("safety-leg-1", eligibleCaller(numberA), warnAll(), lineKey = lineKey)
            await(10000) { capture.results.isNotEmpty() }
            assertEquals(1, capture.results.size)
            assertTrue("synthetic suspicious verdict offline", capture.results.first().riskSuspicious)
            assertEquals(7, capture.results.first().reportCount)
            assertEquals("zero external egress on consent-on synthetic leg", 0, t.externalAttempts.get())
            assertEquals("one GET served", 1, t.getAttempts.get())
        } finally { resetSeams() }
    }

    // ---------- init-throw: startup failure kills loudly, zero bound BEFORE throw ----------

    @Test
    fun initFailureNoFilesDirHardFailClosedThrowKillsStartupZeroBoundBeforeThrow() {
        resetSeams()
        var thrown: Throwable? = null
        try {
            ScamFixtureBinder.bindAtStartup(null)
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull("startup failure must throw (kill process start)", thrown)
        assertTrue("fail-closed IllegalState", thrown is IllegalStateException)
        val bound = ScamCallCheckLookups.testTransport
        assertNotNull("zero transport bound BEFORE throw: NEVER null -> NEVER real HTTP fallback", bound)
        assertTrue("fail-closed zero transport bound before throw", bound is ZeroOfflineTransport)
    }

    @Test
    fun providerOnCreateStartupFailureThrowsKillNotSilentContinue() {
        resetSeams()
        val provider = ScamFixtureInitProvider()
        var thrown: Throwable? = null
        try {
            provider.onCreate()
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull("provider init failure must throw (kill), not catch-only-logs silent continue", thrown)
        val bound = ScamCallCheckLookups.testTransport
        assertNotNull("bound never null even when init throws", bound)
        assertTrue("fail-closed zero transport", bound is ZeroOfflineTransport)
        resetSeams()
    }

    // ---------- cleared disarm: fake-or-nothing zero transport, never real HTTP ----------

    private class FakeFilesDirContext : android.content.ContextWrapper(null) {
        var dir: File? = null
        override fun getFilesDir(): File? = dir
    }

    private fun clearIntent(): android.content.Intent = object : android.content.Intent(OfflineScamTransportReceiver.ACTION_CLEAR) {
        override fun getAction(): String? = OfflineScamTransportReceiver.ACTION_CLEAR
    }

    private fun armIntent(keep: Int): android.content.Intent = object : android.content.Intent(OfflineScamTransportReceiver.ACTION_ARM) {
        override fun getAction(): String? = OfflineScamTransportReceiver.ACTION_ARM
        override fun getStringExtra(name: String?): String? = when (name) {
            OfflineScamTransportReceiver.EXTRA_MODE -> "verdict"
            OfflineScamTransportReceiver.EXTRA_RISK -> "suspicious"
            else -> null
        }
        override fun getIntExtra(name: String?, defaultValue: Int): Int = when (name) {
            OfflineScamTransportReceiver.EXTRA_CODE -> 200
            OfflineScamTransportReceiver.EXTRA_REPORT_COUNT -> 3
            OfflineScamTransportReceiver.EXTRA_KEEP -> keep
            else -> defaultValue
        }
        override fun getLongExtra(name: String?, defaultValue: Long): Long = when (name) {
            OfflineScamTransportReceiver.EXTRA_DELAY_MS -> 0L
            else -> defaultValue
        }
    }

    @Test
    fun clearedDisarmBindsZeroTransportNeverRealHttpFlagDeleted() {
        val dir = File("/var/tmp/opencode/safety-clear-${System.nanoTime()}").apply { mkdirs() }
        val ctx = FakeFilesDirContext().apply { this.dir = dir }
        try {
            // arm flag POSITIVELY PRESENT before CLEAR (keep=1 persists it) -
            // never a vacuous no-flag clear.
            ScamCallCheckLookups.resetEngineForTest()
            OfflineScamTransportReceiver().onReceive(ctx, armIntent(keep = 1))
            val flag = File(dir, ScamFixtureBinder.ARM_FLAG_FILE)
            assertTrue("arm flag positively present before CLEAR", flag.exists())
            val before = ScamCallCheckLookups.testTransport
            assertTrue("armed OfflineScamTransport baseline", before is OfflineScamTransport)
            val baselineGets = (before as OfflineScamTransport).getAttempts.get()
            // CLEAR
            OfflineScamTransportReceiver().onReceive(ctx, clearIntent())
            assertFalse("arm flag deleted by CLEAR", flag.exists())
            val bound = ScamCallCheckLookups.testTransport
            assertNotNull(bound)
            assertTrue("CLEAR disarms to fake-or-nothing zero transport", bound is ZeroOfflineTransport)
            assertFalse("never OfflineScamTransport after CLEAR", bound is OfflineScamTransport)
            assertEquals("bound counter baseline retained across clear", baselineGets, (before as OfflineScamTransport).getAttempts.get())
            // AFTER PROCESS RESTART (kill relaunch): startup rebinds with the
            // cleared flag absent -> still zero, never a re-arm, never real HTTP.
            val relaunch = ScamFixtureBinder.bindAtStartup(dir)
            assertTrue(relaunch.contains("arm_flag_absent=true"))
            val after = ScamCallCheckLookups.testTransport
            assertNotNull(after)
            assertTrue("restart still zero transport after CLEAR", after is ZeroOfflineTransport)
            assertFalse("restart never re-arms OfflineScamTransport after CLEAR", after is OfflineScamTransport)
        } finally { resetSeams() }
    }

    @Test
    fun clearedWindowConsentOnLegZeroUnearnedVerdictZeroExternal() {
        val dir = File("/var/tmp/opencode/safety-clearleg-${System.nanoTime()}").apply { mkdirs() }
        val ctx = FakeFilesDirContext().apply { this.dir = dir }
        try {
            // arm flag positively present (keep=1) before CLEAR - honest window.
            ScamCallCheckLookups.resetEngineForTest()
            OfflineScamTransportReceiver().onReceive(ctx, armIntent(keep = 1))
            assertTrue("arm flag present before CLEAR", File(dir, ScamFixtureBinder.ARM_FLAG_FILE).exists())
            OfflineScamTransportReceiver().onReceive(ctx, clearIntent())
            assertFalse("flag gone after CLEAR", File(dir, ScamFixtureBinder.ARM_FLAG_FILE).exists())
            val capture = Capture()
            ScamCallCheckLookups.ownerStore = { warnAll() }
            ScamCallCheckLookups.localListStillStore = { realReadyStore() }
            ScamCallCheckLookups.listener = capture
            ScamCallCheckLookups.start("safety-leg-1", eligibleCaller(numberA), warnAll(), lineKey = lineKey)
            await(10000) { capture.unavailable.get() > 0 }
            settleLateVerdicts()
            assertTrue("cleared window: no verdict", capture.results.isEmpty())
            assertEquals("zero unearned verdicts", 0, capture.results.size)
        } finally { resetSeams() }
    }

    @Test
    fun failedFlagDeletionClearReportsFailureNeverSuccessOnFailureStaysFailClosed() {
        val dir = File("/var/tmp/opencode/safety-clearfail-${System.nanoTime()}").apply { mkdirs() }
        val ctx = FakeFilesDirContext().apply { this.dir = dir }
        try {
            ScamCallCheckLookups.resetEngineForTest()
            OfflineScamTransportReceiver().onReceive(ctx, armIntent(keep = 1))
            val flag = File(dir, ScamFixtureBinder.ARM_FLAG_FILE)
            assertTrue("arm flag present", flag.exists())
            // make deletion fail: replace the flag path with a non-empty directory
            flag.delete()
            flag.mkdirs()
            File(flag, "child").writeText("x")
            OfflineScamTransportReceiver().onReceive(ctx, clearIntent())
            val readback = File(dir, "scam_transport_fixture.txt")
            assertTrue("failure surfaced in readback", readback.exists() && readback.readText().contains("FAILURE"))
            assertFalse("never success-on-failure", readback.readText().contains("cleared armed=false fake_or_nothing=true never_real_http=true"))
            val bound = ScamCallCheckLookups.testTransport
            assertNotNull(bound)
            assertTrue("fixture stays fail-closed zero transport on deletion failure", bound is ZeroOfflineTransport)
            assertTrue("undeleted arm flag honestly still present restart_rearm_possible", flag.exists())
        } finally { resetSeams() }
    }
}
