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
    fun serviceTeardownStillReleasesEveryCallback() {
        val teardown = source.substringAfter("fun onServiceDestroyed()").take(600)
        assertTrue(teardown.contains("unregisterCallback"))
    }

    // Issue #29 D1: the presentation gate must be decided before the first
    // contact lookup in both identity builders, and the no-lookup path must
    // forget any cached contact (allowed->restricted transition).
    @Test
    fun presentationGatePrecedesContactLookupInPrimaryInfo() {
        val body = section("private fun buildUnifiedInfo", "\n    private fun ")
        val gate = body.indexOf("presentationAllowsIdentity")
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
        val gate = body.indexOf("presentationAllowsIdentity")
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
