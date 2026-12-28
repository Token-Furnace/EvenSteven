package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1372: deleting a SIP line must sign it off at the server.
 *
 * LinphoneEngine needs a real liblinphone Core (and Android runtime), so this
 * is a source pin, like LinphoneVideoSwitchResyncTest / LinphoneUnprotectedOfferWiringTest.
 * It pins the shape of the fix in
 * engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:
 *
 *  - removeAccount clears the local maps and reports UNREGISTERED synchronously,
 *  - disables registration and calls linAccount.refreshRegister() to queue the
 *    REGISTER Expires: 0 sign-off (RFC 3261 10.2.2),
 *  - defers core.removeAccount(linAccount) behind a posted finalize runnable
 *    scheduled with UNREGISTER_SIGNOFF_TIMEOUT_MS (2000 ms),
 *  - bounds/finalizes that pending drop on re-add and shutdown, and the orphan
 *    purge skips it.
 *
 * The engine source is read from -Dlinphone.engine.source=<path> when set
 * (RED: clean-main copy; GREEN: patched copy), otherwise from the repo path.
 */
class LinphoneUnregisterSignoffTest {

    private val source: String by lazy {
        val override = System.getProperty("linphone.engine.source")
        val candidates = if (override.isNullOrBlank()) {
            listOf(
                File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
                File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
            )
        } else {
            listOf(File(override))
        }
        val file = candidates.firstOrNull { it.exists() }
            ?: error("cannot find LinphoneEngine.kt (set -Dlinphone.engine.source=<path>)")
        file.readText()
    }

    private fun index(text: String, needle: String, from: Int = 0): Int =
        text.indexOf(needle, from).also {
            assertTrue("missing: $needle", it >= 0)
        }

    /** Extract a function body, ignoring braces in comments and string literals. */
    private fun functionBody(signature: String): String {
        val start = index(source, signature)
        val open = index(source, "{", start)
        var depth = 0
        var i = open
        var inLineComment = false
        var inBlockComment = false
        var inString = false
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            when {
                inLineComment -> if (c == '\n') inLineComment = false
                inBlockComment -> if (c == '*' && next == '/') {
                    inBlockComment = false
                    i++
                }
                inString -> {
                    if (c == '\\') i++
                    else if (c == '"') inString = false
                }
                c == '/' && next == '/' -> {
                    inLineComment = true
                    i++
                }
                c == '/' && next == '*' -> {
                    inBlockComment = true
                    i++
                }
                c == '"' -> inString = true
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
            i++
        }
        error("unbalanced braces for $signature")
    }

    @Test
    fun removeAccountQueuesRegisterSignoffBeforeNativeDrop() {
        val body = functionBody("private fun removeAccount(id: String)")

        // The sign-off refresh is the core of the fix: clean main has only the
        // immediate core.removeAccount() and no refreshRegister() call.
        val refresh = index(body, "linAccount.refreshRegister()")
        val disable = index(body, "params.isRegisterEnabled = false")
        assertTrue("register must be disabled before the sign-off refresh", disable < refresh)
        // #1372 Done-when: the sign-off is a REGISTER with expiry 0. The params
        // change must ask for expiry 0 with the disable and install it before
        // the refresh / queued update.
        val expiresZero = index(body, "params.expires = 0")
        val installParams = index(body, "linAccount.params = params")
        assertTrue("expiry 0 must be set with the disable", expiresZero > disable)
        assertTrue("expiry 0 params must be installed before the sign-off refresh", installParams < refresh)

        // The native drop is deferred behind a posted finalize runnable, not
        // called synchronously from removeAccount.
        val schedule = index(body, "schedulePendingUnregister(id, linAccount)")
        assertTrue(
            "removeAccount must defer the native drop via schedulePendingUnregister",
            schedule > refresh
        )
        val scheduleBody = functionBody("private fun schedulePendingUnregister(id: String, linAccount: Account)")
        assertTrue(
            "sign-off task must be scheduled with UNREGISTER_SIGNOFF_TIMEOUT_MS",
            index(scheduleBody, "mainHandler.postDelayed(runnable, UNREGISTER_SIGNOFF_TIMEOUT_MS)") >= 0
        )
        assertTrue(
            "removeAccount must keep the native account alive behind a bounded window",
            index(source, "UNREGISTER_SIGNOFF_TIMEOUT_MS = 2000L") >= 0
        )

        // finalizePendingUnregister() is the idempotent early/forced drop and
        // must actually call core.removeAccount on the held native object.
        val finalize = index(source, "private fun finalizePendingUnregister(id: String)")
        val finalizeDrop = index(source, "core.removeAccount(linAccount)", finalize)
        assertTrue(
            "finalizePendingUnregister must drop the native Account",
            finalizeDrop > finalize
        )

        // The local delete still reports synchronously, after the sign-off is
        // queued (the only deferred work is the native drop).
        val unregistered = index(
            body,
            "listener.onRegistrationChanged(AccountStatus(id, RegistrationState.UNREGISTERED))"
        )
        assertTrue(
            "UNREGISTERED must be reported after the sign-off is queued",
            unregistered > index(body, "schedulePendingUnregister(id, linAccount)")
        )
    }

    @Test
    fun localMapsClearedBeforeSignoffAndPendingFinalizedOnReaddAndShutdown() {
        val body = functionBody("private fun removeAccount(id: String)")

        // Local state is gone before the sign-off attempt: a re-added account
        // cannot inherit liveness/registration state, and UNREGISTERED is
        // synchronous.
        val accountsRemove = index(body, "accounts.remove(id)")
        val metaRemove = index(body, "accountMeta.remove(id)")
        val fieldsRemove = index(body, "registrationFields.remove(id)")
        val refresh = index(body, "linAccount.refreshRegister()")
        val schedule = index(body, "schedulePendingUnregister(id, linAccount)")
        assertTrue(
            "local maps must be cleared before the sign-off refresh",
            accountsRemove < metaRemove && metaRemove < fieldsRemove && fieldsRemove < refresh
        )
        assertTrue(
            "local maps must be cleared before the deferred native drop",
            refresh < schedule
        )

        // Pending bookkeeping exists, is bounded by the documented constant,
        // and has an idempotent single-id finalize plus a bulk finalize.
        assertTrue("missing: pendingUnregisters", index(source, "private val pendingUnregisters") >= 0)
        assertTrue(
            "missing: pendingUnregisterRunnables",
            index(source, "private val pendingUnregisterRunnables") >= 0
        )
        assertTrue(
            "missing: finalizePendingUnregister(id)",
            index(source, "private fun finalizePendingUnregister(id: String)") >= 0
        )
        assertTrue(
            "missing: finalizePendingUnregisters()",
            index(source, "private fun finalizePendingUnregisters()") >= 0
        )
        assertTrue(
            "missing: UNREGISTER_SIGNOFF_TIMEOUT_MS = 2000L",
            index(source, "UNREGISTER_SIGNOFF_TIMEOUT_MS = 2000L") >= 0
        )

        // Re-adding the same id finalizes the old deferred drop before addAccount().
        val syncStart = index(source, "override fun syncAccounts(list: List<SipAccount>)")
        val readdFinalize = index(source, "finalizePendingUnregister(acc.id)", syncStart)
        val readdAdd = index(source, "addAccount(", readdFinalize)
        assertTrue(
            "re-add must finalizePendingUnregister(acc.id) before addAccount()",
            readdFinalize > syncStart && readdAdd > readdFinalize
        )

        // Shutdown cancels the pending task, iterates to flush queued sign-offs,
        // removes all, finalizes the rest, and only then detaches the listener.
        val shutdown = index(source, "override fun shutdown(): Boolean")
        val shutdownIterate = index(source, "core.iterate()", shutdown)
        val shutdownFinalize = index(source, "finalizePendingUnregisters()", shutdown)
        val shutdownDetach = index(source, "core.removeListener(coreListener)", shutdown)
        assertTrue(
            "shutdown must iterate to flush queued sign-offs before removeAll/finalize",
            shutdownIterate > shutdown && shutdownFinalize > shutdownIterate
        )
        assertTrue(
            "shutdown must finalize pending drops before removing the core listener",
            shutdownDetach > shutdownFinalize
        )

        // The orphan-core purge skips a native account that still owes a sign-off.
        val purgeComment = index(source, "// Purge any orphaned accounts in liblinphone Core")
        val purgeSkip = index(source, "pendingUnregisters.values.any { it === coreAcc }", purgeComment)
        val purgeRemove = index(source, "core.removeAccount(coreAcc)", purgeComment)
        assertTrue(
            "orphan purge must skip accounts pending unregister before removing them",
            purgeSkip > purgeComment && purgeRemove > purgeSkip
        )

        // removeAll() documents the bounded/pending behavior instead of implying
        // a synchronous native drop.
        val removeAll = index(source, "override fun removeAll()")
        val removeAllComment = index(source, "bounded sign-off window", removeAll)
        assertTrue(
            "removeAll() comment must explain the bounded sign-off window",
            removeAllComment > removeAll
        )
    }
}