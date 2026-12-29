package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1372 follow-up (#1455 S25 401): the deleted line's sign-off REGISTER
 * Expires: 0 gets a 401 challenge; the stack must repeat it with credentials
 * (RFC 3261 22.2) and complete the normal authenticated sign-off. The engine
 * must retain ONLY the deleted line's required account context (its stale
 * AuthInfo login refs) until the sign-off completes, bound the retries, keep
 * unrelated accounts unaffected, never re-register the deleted line, and log
 * no secrets.
 *
 * Source pin, like LinphoneUnregisterSignoffTest: reads LinphoneEngine.kt from
 * -Dlinphone.engine.source=<path> when set (RED: clean-main copy; GREEN:
 * patched copy), otherwise the repo path. RED-first: every pin fails on clean
 * main, which drops the login context synchronously and never completes an
 * authenticated sign-off.
 */
class LinphoneSignoff401RetryTest {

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
    fun removeAccountRetainsOnlyDeletedLinesLoginContextForSignoff() {
        val body = functionBody("private fun removeAccount(id: String)")

        // The stale-AuthInfo cleanup snapshots the refs instead of dropping
        // them while a sign-off is queued: clean main removes them inline.
        val snapshot = index(body, "staleAuths.add(info)")
        val stillUsedGuard = index(body, "matchesOld && !stillUsed")
        assertTrue("stale refs collected only for old users not still used", stillUsedGuard < snapshot)

        // Retention is per deleted line id and happens only when the sign-off
        // was queued; without a queued sign-off the stale AuthInfo leaves at
        // once (closed engine / refresh refused).
        val retain = index(body, "pendingSignoffAuthInfos[id] = staleAuths.toList()")
        val queued = index(body, "if (signoffQueued) {")
        val immediate = index(body, "staleAuths.forEach { runCatching { core.removeAuthInfo(it) } }")
        assertTrue("retention must sit in the signoffQueued branch", retain > queued)
        assertTrue("immediate drop must sit in the else branch", immediate > retain)
        val elseBranch = index(body, "} else {", queued)
        assertTrue("immediate drop must follow the else", immediate > elseBranch)

        // Only this line's stale refs are retained: the map is id -> refs and
        // stillUsed (unrelated accounts') AuthInfo never enters it.
        assertTrue("missing pendingSignoffAuthInfos map", index(source, "pendingSignoffAuthInfos = HashMap<String, List<AuthInfo>>()") >= 0)
    }

    @Test
    fun challengeThenClearedCompletesAuthenticatedSignoff() {
        // The registration callback watches the pending (deleted-line) account
        // before the live-account handling, so completion is observable.
        val callback = functionBody(
            "override fun onAccountRegistrationStateChanged("
        )
        assertTrue(
            "pending sign-off must be observed before handleRegistration",
            index(callback, "observePendingSignoff(account, state)") < index(callback, "handleRegistration(account, state, message)")
        )

        val observe = functionBody("private fun observePendingSignoff(account: Account, state: LinRegState)")
        // Fake server challenge then 200: Cleared (unregister 200) finalizes
        // the pending sign-off and drops the retained context at completion.
        val cleared = index(observe, "LinRegState.Cleared -> finalizePendingUnregister(id)")
        assertTrue("Cleared must complete the sign-off", cleared >= 0)
        // A 401 challenge re-arms the bounded window for the stack's repeat
        // with credentials; any other failure is terminal.
        val challenge = index(observe, "if (code == 401) extendPendingSignoff(id)")
        val terminal = index(observe, "else finalizePendingUnregister(id)")
        assertTrue("401 challenge must extend, other failures finalize", challenge < terminal)
        val codeRead = index(observe, "account.errorInfo?.protocolCode")
        assertTrue("challenge detection must read the protocol code", codeRead < challenge)
        // The deleted line already reported UNREGISTERED locally: the watcher
        // must never publish or re-register it.
        assertTrue(
            "watcher must not publish registration state",
            observe.indexOf("listener.onRegistrationChanged") < 0
        )
        assertTrue(
            "watcher must not refresh registers for the deleted line",
            observe.indexOf("refreshRegister(") < 0
        )
    }

    @Test
    fun repeatRefusalBoundedRetries() {
        val extend = functionBody("private fun extendPendingSignoff(id: String)")
        // Bounded retries: past the cap the retained context is finalized, not
        // re-armed forever against a server that keeps refusing.
        val capGuard = index(extend, "extensions > SIGN_OFF_AUTH_EXTENSIONS_MAX")
        val giveUp = index(extend, "finalizePendingUnregister(id)", capGuard)
        assertTrue("over-cap challenge must finalize instead of re-arming", giveUp > capGuard)
        val rearm = index(extend, "mainHandler.postDelayed(runnable, UNREGISTER_SIGNOFF_TIMEOUT_MS)")
        assertTrue("within-cap challenge re-arms the bounded window", rearm > giveUp)
        val count = index(extend, "pendingSignoffAuthExtensions[id] = extensions")
        assertTrue("extension count must be recorded per id", count >= 0)
        assertTrue(
            "retry cap must be a bounded constant",
            index(source, "SIGN_OFF_AUTH_EXTENSIONS_MAX = 3") >= 0
        )
    }

    @Test
    fun completionDropsRetainedContextReaddAndShutdown() {
        // finalizePendingUnregister drops the retained login refs with the
        // native account (completion, timeout, re-add, shutdown).
        val finalize = functionBody("private fun finalizePendingUnregister(id: String)")
        assertTrue(
            "finalize must drop retained AuthInfo",
            index(finalize, "dropSignoffAuth(id)") < index(finalize, "core.removeAccount(linAccount)")
        )
        val drop = functionBody("private fun dropSignoffAuth(id: String)")
        assertTrue(
            "retained refs removed only through core.removeAuthInfo",
            index(drop, "core.removeAuthInfo(it)") >= 0
        )
        assertTrue(
            "extension bookkeeping cleared with the refs",
            index(drop, "pendingSignoffAuthExtensions.remove(id)") >= 0
        )
        // Shutdown is terminal: retained login context does not outlive it.
        val shutdown = functionBody("override fun shutdown(): Boolean")
        assertTrue(
            "shutdown must drop retained login context",
            index(shutdown, "dropAllRetainedSignoffAuth()") >= 0
        )
        val bulk = functionBody("private fun finalizePendingUnregisters()")
        assertTrue(
            "bulk finalize must cover retained-auth ids too",
            index(bulk, "pendingSignoffAuthInfos.keys") >= 0
        )
        // The bounded-window task finalizes through the same single path.
        val schedule = functionBody("private fun schedulePendingUnregister(id: String, linAccount: Account)")
        assertTrue(
            "timeout task must finalize the pending sign-off",
            index(schedule, "finalizePendingUnregister(id)") >= 0
        )
    }

    @Test
    fun noSecretsInSignoffLogs() {
        // Credential fields are never read or logged in the sign-off retention
        // paths: the retained refs are dropped by reference only.
        val dropStart = index(source, "private fun dropSignoffAuth(id: String)")
        val dropEnd = index(source, "private fun cancelRecovery(id: String)", dropStart)
        val dropRegion = source.substring(dropStart, dropEnd)
        assertTrue("dropSignoffAuth must not read or log credentials", dropRegion.indexOf("password") < 0)
        val observeStart = index(source, "private fun observePendingSignoff(")
        val observeEnd = index(source, "private fun extendPendingSignoff(id: String)", observeStart)
        val observeRegion = source.substring(observeStart, observeEnd)
        assertTrue("watcher must not read or log credentials", observeRegion.indexOf("password") < 0)
        val extendStart = observeEnd
        val extendEnd = index(source, "// Issue #1372 follow-up: drop the retained login context", extendStart)
        val extendRegion = source.substring(extendStart, extendEnd)
        assertTrue("extender must not read or log credentials", extendRegion.indexOf("password") < 0)
    }
}