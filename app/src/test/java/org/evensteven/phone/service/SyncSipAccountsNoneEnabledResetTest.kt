package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1325 LEGc: a none-enabled store reset (Delete/toggle-off of the last
 * enabled line, or only disabled lines) must NOT removeAll() accounts that
 * hold live calls - engine.removeAll() is unguarded, and the #1314
 * postponement lives downstream in syncAccounts's orphan purge. The
 * none-enabled branch must fall through to the guarded syncAccounts path so
 * live-call orphans are postponed until their calls ended (removal of the
 * rest still happens in the purge). RED on the pre-fix head (branch called
 * engine?.removeAll() and never the guarded syncAccounts), GREEN after.
 */
class SyncSipAccountsNoneEnabledResetTest {
    private fun coordinator(): String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val noneEnabledBranch: String by lazy {
        val fn = coordinator().substringAfter("fun syncSipAccounts(")
        val noneAt = fn.indexOf("accounts.none { it.enabled }")
        assertTrue("syncSipAccounts none-enabled branch missing", noneAt >= 0)
        val end = fn.indexOf("val eng = ensureEngine()", noneAt)
        assertTrue("none-enabled branch must end before ensureEngine()", end > noneAt)
        fn.substring(noneAt, end)
    }

    @Test
    fun noneEnabledResetDefersToGuardedSyncAccountsInsteadOfRemoveAll() {
        assertFalse(
            "none-enabled reset must not call the unguarded engine.removeAll(" +
                "(tears live-call accounts down mid-call)",
            noneEnabledBranch.contains("engine.removeAll(") ||
                noneEnabledBranch.contains("engine?.removeAll(")
        )
        assertTrue(
            "none-enabled reset must fall through to the guarded eng.syncAccounts(accounts) so " +
                "the orphan purge postpones live-call lines",
            noneEnabledBranch.contains("syncAccounts(")
        )
    }

    @Test
    fun noneEnabledResetKeepsStatusAndNotificationSideEffects() {
        assertTrue(
            "none-enabled reset must still clear _accountStatuses",
            noneEnabledBranch.contains("_accountStatuses.value = emptyMap()")
        )
        assertTrue(
            "none-enabled reset must still refresh the status notification",
            noneEnabledBranch.contains("updateStatusNotification(appContext)")
        )
    }

    private fun engineSource(): String = listOf(
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    @Test
    fun guardedSyncAccountsOrphanPurgePostponesLiveLines() {
        // The repair relies on the already-pinned purge postponing live-call orphans.
        val engine = engineSource()
        val purge = engine.substringAfter("val orphanedLive = orphaned.filter { lineHasLiveCall(it) }")
        assertTrue("orphan purge must classify live-call orphans", purge.contains("lineHasLiveCall"))
        val addAt = purge.indexOf("pendingRemovals.add(id)")
        val logAt = purge.indexOf("SIP line removal postponed until its call ended (#1314)")
        assertTrue("live orphan must be postponed (pendingRemovals.add)", addAt in 0 until purge.length)
        assertTrue("postponement must log", logAt > addAt)
    }
}