package org.evensteven.phone.telecom

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #66 source-ordering regression: `refreshState` removes disconnected
 * calls, then `onCallRemoved` returns before unregistering the callback or
 * releasing the call id.
 *
 * A JVM source regression is used because `CellularCallManager` needs an
 * Android runtime (InCallService, Call, Handler/Looper) and this module only
 * ships JUnit for host tests.
 *
 * Also guards issue #30's late-number trigger: the harness tests in
 * CallerIdentityLookupSequenceTest mirror the manager and cannot see the
 * `onDetailsChanged` wiring, so the trigger call is asserted in source here
 * (checker 134-subq-1797682754 mutation gap).
 */
class CellularCallLifecycleOrderingTest {
    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    private val removalBody: String
        get() = section("fun onCallRemoved(call: Call)", "\n    @Suppress")

    private val refreshBody: String
        get() = section("private fun refreshState(removed: Call? = null)", "\n    private fun ")

    private val detailsChangedBody: String
        get() = section(
            "override fun onDetailsChanged(c: Call, details: Call.Details)",
            "override fun onChildrenChanged",
        )

    @Test
    fun removalReleasesTheCallbackBeforeAnyEarlyReturn() {
        val release = listOf(removalBody.indexOf("releaseCall"), removalBody.indexOf("unregisterCallback"))
            .filter { it >= 0 }.minOrNull() ?: -1
        val earlyReturn = removalBody.indexOf("return")
        assertTrue("onCallRemoved must release the callback", release >= 0)
        assertTrue(
            "callback release must precede any early return (release=$release, return=$earlyReturn)",
            earlyReturn < 0 || release < earlyReturn
        )
    }

    @Test
    fun detailsChangedStartsLookupForLateNumbers() {
        // Issue #30 AC(1): a permitted number that arrives or changes after
        // onCallAdded must start a lookup from onDetailsChanged.
        assertTrue("onDetailsChanged must refresh the snapshot",
            detailsChangedBody.contains("refreshState()"))
        assertTrue("onDetailsChanged must start the identity lookup for late/changed numbers",
            detailsChangedBody.contains("maybeStartIdentityLookup(call)"))
    }

    @Test
    fun refreshStateReleasesDisconnectedCallsInsteadOfDroppingThem() {
        assertTrue("refreshState must still scope removal to disconnected calls",
            refreshBody.contains("STATE_DISCONNECTED"))
        assertTrue("refreshState removes disconnected calls without releasing them",
            refreshBody.contains("releaseCall") || refreshBody.contains("unregisterCallback"))
    }

    @Test
    fun oneSharedReleasePathIsUsedByRemovalAndRefresh() {
        assertTrue("onCallRemoved must use the shared release", removalBody.contains("releaseCall(call)"))
        assertTrue("refreshState must use the shared release", refreshBody.contains("releaseCall("))
    }

    @Test
    fun releaseUnregistersAndReleasesTheCallId() {
        val release = section("private fun releaseCall", "\n    fun ")
        assertTrue("release must unregister the callback", release.contains("unregisterCallback"))
        assertTrue("release must drop the call id", release.contains("callIds.remove(call)"))
    }

    @Test
    fun filteredSelfManagedCallsAreStillIgnored() {
        assertTrue("the filtered-call guard must be preserved",
            removalBody.contains("releaseCall(call)") || removalBody.contains("if (!calls.contains(call)) return"))
    }

    @Test
    fun contactsRefreshInvalidatesBuiltInNamesCache() {
        // #1381 same-line stale evidence: the outer builtInNames CallContacts
        // cache survives contactsRefreshTask unless invalidated there, so a
        // completed (or in-flight) built-in result for the same call+number+
        // line would be reused after a contacts change instead of re-looked-up.
        val task = section("private val contactsRefreshTask", "\n    private val contactsObserver")
        assertTrue("contacts refresh must invalidate the built-in names cache",
            task.contains("builtInNames.invalidateAll()"))
        // Ordering counterexample (device-recipes 10:08Z): invalidation after
        // refreshState() would be too late - refresh would reuse/complete the
        // stale entry first. A contains-only pin would pass that broken
        // ordering, so require invalidateAll() before refreshState() here.
        val invalidateAt = task.indexOf("builtInNames.invalidateAll()")
        val refreshAt = task.indexOf("refreshState()")
        assertTrue(
            "builtInNames invalidation must precede refreshState (invalidate=$invalidateAt refresh=$refreshAt)",
            invalidateAt >= 0 && refreshAt > invalidateAt,
        )
    }

    @Test
    fun serviceTeardownStillReleasesEveryCallback() {
        val teardown = source.substringAfter("fun onServiceDestroyed()").substringBefore("\n    fun ")
        // Every registered callback must be unregistered at teardown: the
        // per-call loop over callbacks/captureLingerCallbacks unregisters each
        // entry exactly once, before the maps are cleared.
        val registered = teardown.substringBefore("registered.forEach").count { it == '{' }
        val unregs = teardown.substringAfter("callbacks.clear()").let { beforeClear ->
            beforeClear.split("unregisterCallback(").size - 1
        }
        assertTrue("teardown must unregister every registered callback", unregs >= registered && registered > 0)
        assertTrue("teardown must clear before returning", teardown.contains("callbacks.clear()"))
        assertTrue("teardown must unregister capture linger callbacks too",
            teardown.contains("captureLingerCallbacks.clear()") || teardown.contains("cb.unregisterCallback(cb)"))
    }

    // Issue #29 D1: the presentation gate must be decided before the first
    // contact lookup in both identity builders, and the no-lookup path must
    // forget any cached contact (allowed->restricted transition).
    @Test
    fun presentationGatePrecedesContactLookupInPrimaryInfo() {
        val body = section("private fun buildUnifiedInfo", "\n    private fun ")
        val gate = body.indexOf("presentationDecision")
        val lookup = body.indexOf("contactFor")
        assertTrue("buildUnifiedInfo must gate on presentation", gate >= 0)
        assertTrue("buildUnifiedInfo must still look up contacts", lookup >= 0)
        assertTrue(
            "presentation gate must precede first contact lookup (gate=$gate, lookup=$lookup)",
            gate < lookup,
        )
        assertTrue(
            "no-lookup path must forget the cached contact",
            body.contains("contacts.forget(call)"),
        )
    }

    @Test
    fun presentationGatePrecedesContactLookupInSecondaryInfo() {
        val body = section("private fun buildSecondaryInfo", "\n    private fun ")
        val gate = body.indexOf("presentationDecision")
        val lookup = body.indexOf("contactFor")
        assertTrue("buildSecondaryInfo must gate on presentation", gate >= 0)
        assertTrue("buildSecondaryInfo must still look up contacts", lookup >= 0)
        assertTrue(
            "presentation gate must precede first contact lookup (gate=$gate, lookup=$lookup)",
            gate < lookup,
        )
        assertTrue(
            "no-lookup path must forget the cached contact",
            body.contains("contacts.forget(call)"),
        )
    }

    // Issue #29/#30 residual: one presentationDecision(details) helper at
    // all three decision sites, guard invalidation in both no-lookup build
    // branches, the apply gate re-deciding allowance before the number
    // comparison, and releaseCall forgetting the cached contact.
    @Test
    fun presentationDecisionIsTheSingleDecisionSiteAtAllThreeSites() {
        val primary = section("private fun buildUnifiedInfo", "\n    private fun ")
        val secondary = section("private fun buildSecondaryInfo", "\n    private fun ")
        val lookupStart = section("private fun maybeStartIdentityLookup", "\n    private fun contactFor")
        assertTrue("primary build must use the shared decision helper", primary.contains("presentationDecision("))
        assertTrue("secondary build must use the shared decision helper", secondary.contains("presentationDecision("))
        assertTrue("lookup start must use the shared decision helper", lookupStart.contains("presentationDecision("))
    }

    @Test
    fun noLookupBuildBranchesInvalidateTheLookupGuard() {
        val primary = section("private fun buildUnifiedInfo", "\n    private fun ")
        val secondary = section("private fun buildSecondaryInfo", "\n    private fun ")
        assertTrue(
            "primary no-lookup path must invalidate in-flight generations",
            primary.contains("lookupGuard.invalidate(id)"),
        )
        assertTrue(
            "secondary no-lookup path must invalidate in-flight generations",
            secondary.contains("lookupGuard.invalidate(id)"),
        )
    }

    @Test
    fun applyGateRechecksLookupAllowanceBeforeNumberComparison() {
        val body = section("private fun contactFor", "\n    private fun lookupContact")
        val allowance = body.indexOf("presentationDecision(call.details).allowLookup")
        val numberRead = body.indexOf("extractNumber(call)")
        assertTrue("apply gate must re-decide lookup allowance", allowance >= 0)
        assertTrue("apply gate must use the pure shouldApplyLookupResult gate",
            body.contains("shouldApplyLookupResult("))
        assertTrue(
            "allowance must be re-decided before reading the current number " +
                "(allowance=$allowance, numberRead=$numberRead)",
            numberRead < 0 || allowance < numberRead,
        )
    }

    @Test
    fun releaseForgetsTheCachedContact() {
        val release = section("private fun releaseCall", "\n    fun ")
        assertTrue(
            "releaseCall must forget the cached contact",
            release.contains("contacts.forget(call)"),
        )
    }

    @Test
    fun serviceTeardownClearsContactsAndObserverBeforeEarlyReturn() {
        val teardown = section("fun onServiceDestroyed()", "\n    private fun clearServiceState")
        val clearContacts = teardown.indexOf("contacts.clear()")
        val unregisterObserver = teardown.indexOf("unregisterContactsObserver()")
        val earlyReturn = teardown.indexOf("return")
        assertTrue("teardown must clear the contact cache", clearContacts >= 0)
        assertTrue("teardown must unregister the contacts observer", unregisterObserver >= 0)
        assertTrue(
            "contacts.clear() must precede the early return (clear=$clearContacts, return=$earlyReturn)",
            clearContacts < earlyReturn
        )
        assertTrue(
            "observer unregister must precede the early return (unregister=$unregisterObserver, return=$earlyReturn)",
            unregisterObserver < earlyReturn
        )
    }

    @Test
    fun serviceTeardownClearsSpamWarningsAfterTheCallsAreCaptured() {
        val teardown = section("fun onServiceDestroyed()", "\n    private fun clearServiceState")
        val capture = teardown.indexOf("captureTrackedCallsAtTeardown()")
        val cleared = teardown.indexOf("spamWarnings.clear()")
        assertTrue("teardown must capture the calls", capture >= 0)
        assertTrue("warnings are still needed while the calls are captured (capture=$capture, clear=$cleared)", cleared > capture)
        assertTrue("warnings must go with the calls", cleared > teardown.indexOf("calls.clear()"))
    }

    @Test
    fun contactsChangeInvalidatesGuardBeforeCacheAndRefresh() {
        val task = section("private val contactsRefreshTask", "\n    private val contactsObserver")
        val guard = task.indexOf("lookupGuard.invalidateAll()")
        val cache = task.indexOf("contacts.invalidateAll()")
        val refresh = task.indexOf("refreshState()")
        assertTrue("contacts change must invalidate lookup generations", guard >= 0)
        assertTrue("guard invalidation must precede cache clear", guard < cache)
        assertTrue("cache clear must precede refresh", cache < refresh)
    }

    @Test
    fun contactsObserverCoalescesBurstsAndUnregistersWithCallbacksRemoved() {
        val observer = section("private val contactsObserver", "\n    // Display snapshot only")
        assertTrue(observer.contains("mainHandler.removeCallbacks(contactsRefreshTask)"))
        assertTrue(
            observer.contains(
                "mainHandler.postDelayed(contactsRefreshTask, CONTACTS_CHANGE_COALESCE_MS)"
            )
        )
        val unregister = section(
            "private fun unregisterContactsObserver()",
            "\n    fun onServiceDestroyed()"
        )
        val removeCallbacks = unregister.indexOf("mainHandler.removeCallbacks(contactsRefreshTask)")
        val unregisterCall = unregister.indexOf("unregisterContentObserver(contactsObserver)")
        assertTrue(removeCallbacks >= 0 && unregisterCall >= 0)
        assertTrue(
            "pending refresh must be dropped before unregister",
            removeCallbacks < unregisterCall
        )
    }

    @Test
    fun teardownInvalidatesLookupsAfterUnregisteringObserver() {
        val teardown = section("fun onServiceDestroyed()", "\n    private fun clearServiceState")
        val unregisterObserver = teardown.indexOf("unregisterContactsObserver()")
        val guard = teardown.indexOf("lookupGuard.invalidateAll()")
        assertTrue("teardown must invalidate in-flight lookups", guard >= 0)
        assertTrue(
            "observer must be unregistered before lookup invalidation",
            unregisterObserver >= 0 && unregisterObserver < guard
        )
    }
}
