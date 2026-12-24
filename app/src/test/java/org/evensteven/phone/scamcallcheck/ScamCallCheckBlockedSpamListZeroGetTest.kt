package org.evensteven.phone.scamcallcheck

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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 obs3 (review #1180 gap4 + privacy reload findings): screening-blocked
 * locally rejected calls stay OFFLINE - locally blocked / spam-listed callers
 * leave with ZERO lookup GETs even under Warn per-line consent (fail-closed),
 * the fetch-time decision revalidates the CURRENT local list state through the
 * real SpamListStore (temporary dirs, real files, production lookupHits path),
 * and healthy reloads / repairs recover exactly-one-GET positives. Made-up 555
 * numbers only; never real caller numbers.
 */
class ScamCallCheckBlockedSpamListZeroGetTest {

    @get:Rule val folder = TemporaryFolder()

    private class Counting : ScamCallCheckTransport {
        val queued = AtomicInteger()
        val sent = AtomicInteger()
        val digits = mutableListOf<String>()
        override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
            queued.incrementAndGet()
            this.digits.add(digits)
            if (recheck()) {
                sent.incrementAndGet()
                onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
            } else {
                onResponse(-1, null)
            }
        }
    }

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<ScamCallCheckLookup>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(lookup) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    private fun caller(
        number: String = "+12025550143",
        identity: CallerIdentity = CallerIdentity.Unsaved,
        spamLists: List<CallRule> = emptyList(),
    ): ScamCallCheckCaller = ScamCallCheckCaller(
        number = number,
        presentation = CallerPresentation.ALLOWED,
        identity = identity,
        homeCountry = "US",
        spamLists = spamLists,
    )

    private fun warnAll(): ScreeningConfig = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
    )

    private fun install(transport: ScamCallCheckTransport, owner: () -> ScreeningConfig?) {
        ScamCallCheckLookups.testTransport = transport
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.ownerStore = owner
    }

    private fun uninstall(vararg callIds: String) {
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = null
        ScamCallCheckLookups.ownerStore = null
        ScamCallCheckLookups.localListStillStore = null
        callIds.forEach { ScamCallCheckLookups.endCall(it) }
    }

    private fun realStore(): org.evensteven.phone.spamlist.SpamListStore =
        org.evensteven.phone.spamlist.SpamListStore(folder.newFolder(), { throw IOException("no network in test") }, { System.currentTimeMillis() })

    @Test
    fun blockedCallerZeroGetEvenWarnConsentAllLines() {
        val cfg = ScreeningConfig(
            enabled = true,
            actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
            explicitDeny = setOf("+12025550143"),
        )
        val store = realStore().apply { load() }
        val t = Counting()
        install(t, { cfg })
        ScamCallCheckLookups.localListStillStore = { store }
        try {
            ScamCallCheckLookups.start("obs3-block-all", caller(), cfg, lineKey = "sim:1")
            assertEquals("blocked caller must not even queue a GET", 0, t.queued.get())
            assertEquals("blocked caller must send nothing even under Warn consent", 0, t.sent.get())
        } finally {
            uninstall("obs3-block-all")
        }
    }

    @Test
    fun spamListedCallerZeroGetEvenWarnConsent() {
        val listed = CallRule.spamList("list-madeup-obs3")
        val store = realStore().apply { load() }
        val t = Counting()
        install(t, { warnAll() })
        ScamCallCheckLookups.localListStillStore = { store }
        try {
            ScamCallCheckLookups.start("obs3-spam", caller(spamLists = listOf(listed)), warnAll(), lineKey = "sim:1")
            assertEquals("spam-listed caller must not even queue a GET", 0, t.queued.get())
            assertEquals("spam-listed caller must send nothing even under Warn consent", 0, t.sent.get())
        } finally {
            uninstall("obs3-spam")
        }
    }

    @Test
    fun denyWinsOverAllowZeroGetEvenWarnConsent() {
        val cfg = ScreeningConfig(
            enabled = true,
            actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
            explicitDeny = setOf("+12025550143"),
            explicitAllow = setOf("+12025550143"),
        )
        val store = realStore().apply { load() }
        val t = Counting()
        install(t, { cfg })
        ScamCallCheckLookups.localListStillStore = { store }
        try {
            ScamCallCheckLookups.start("obs3-deny-allow", caller(), cfg, lineKey = "sim:1")
            assertEquals(0, t.queued.get())
            assertEquals("deny must win over allow: zero transport even under Warn consent", 0, t.sent.get())
        } finally {
            uninstall("obs3-deny-allow")
        }
    }

    @Test
    fun realStorePendingLoadZeroGetUntilReadyThenExactlyOne() {
        val store = realStore()
        val consulted = AtomicInteger(0)
        val t = Counting()
        install(t, { warnAll() })
        ScamCallCheckLookups.localListStillStore = { consulted.incrementAndGet(); store }
        try {
            ScamCallCheckLookups.start("obs3-pending-1", caller(number = "+12025550199"), warnAll(), lineKey = "sim:1")
            assertEquals("store not loaded yet: zero GET counters during pending", 0, t.sent.get())
            store.load()
            assertTrue("healthy load ready", store.awaitLoaded(0))
            assertEquals("store consulted during pending recheck", 1, consulted.get())
            ScamCallCheckLookups.start("obs3-pending-2", caller(number = "+12025550199"), warnAll(), lineKey = "sim:1")
            assertEquals("after ready the unlisted caller sends exactly one GET", 1, t.sent.get())
        } finally {
            uninstall("obs3-pending-1", "obs3-pending-2")
        }
    }

    @Test
    fun realStoreDegradedCorruptZeroGetRepairedHealthyExactlyOne() {
        val dir = folder.newFolder("obs3-degraded")
        val store = org.evensteven.phone.spamlist.SpamListStore(dir, { throw IOException("no network in test") }, { System.currentTimeMillis() })
        dir.resolve("lists.json").writeText("broken")
        val consulted = AtomicInteger(0)
        val t = Counting()
        install(t, { warnAll() })
        ScamCallCheckLookups.localListStillStore = { consulted.incrementAndGet(); store }
        try {
            store.load()
            assertFalse("broken index degrades", store.awaitLoaded(0))
            ScamCallCheckLookups.start("obs3-degraded-1", caller(number = "+12025550199"), warnAll(), lineKey = "sim:1")
            assertEquals("degraded store: zero GET fail-closed", 0, t.sent.get())
            dir.resolve("lists.json").writeText("[]")
            store.load()
            assertTrue("repaired healthy reload ready", store.awaitLoaded(0))
            assertEquals("store consulted degraded case", 1, consulted.get())
            ScamCallCheckLookups.start("obs3-degraded-2", caller(number = "+12025550199"), warnAll(), lineKey = "sim:1")
            assertEquals("store consulted repaired case too", 2, consulted.get())
            assertEquals("repaired healthy: consented eligible exactly one GET", 1, t.sent.get())
        } finally {
            uninstall("obs3-degraded-1", "obs3-degraded-2")
        }
    }

    @Test
    fun queuedDenyBlockLandingBeforeFetchZeroGet() {
        val deny = AtomicBoolean(false)
        val owner: () -> ScreeningConfig = {
            ScreeningConfig(
                enabled = true,
                actions = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.lookup("scamcallcheck"), CallAction.WARN),
                explicitDeny = if (deny.get()) setOf("+12025550199") else emptySet(),
            )
        }
        val store = realStore().apply { load() }
        val release = java.util.concurrent.CountDownLatch(1)
        val fired = AtomicInteger(0)
        val recheckWasTrue = AtomicBoolean(false)
        val transport = object : ScamCallCheckTransport {
            override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
                fired.incrementAndGet()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                recheckWasTrue.set(recheck())
                if (recheckWasTrue.get()) onResponse(200, """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}""")
                else onResponse(0, null)
            }
        }
        install(transport, owner)
        ScamCallCheckLookups.localListStillStore = { store }
        var box: java.util.concurrent.ExecutorService? = null
        try {
            box = java.util.concurrent.Executors.newSingleThreadExecutor()
            val done = box.submit {
                ScamCallCheckLookups.start("obs3-queued-1", caller(number = "+12025550199"), owner(), lineKey = "sim:1")
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (fired.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals("transport dispatched while queued", 1, fired.get())
            deny.set(true) // block lands while the GET is queued, before it leaves
            release.countDown()
            done.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("block landing before the fetch must cancel: zero GET", false, recheckWasTrue.get())
        } finally {
            box?.shutdownNow()
            uninstall("obs3-queued-1")
        }
    }
}
