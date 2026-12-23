package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 DEFECT REPRO (proposed tests 4 and 5 in the lead hunt, suspects
 * S8/S9/S10/S15): `ProviderMessageService` dispatches provider sends with
 * `runCatching { deliver(...) }` and discards every exception with no log
 * and no status finalization, and `deliver()` returns silently when the
 * line's port has vanished (`portOf(...) ?: return`). A throwing provider
 * port or a vanished port therefore leaves the queued message in SENDING
 * forever: the send failure is never recorded as FAILED/UNKNOWN and never
 * logged by category. That is the silent swallow `docs/SMS-ROLE-DUTIES.md:39/:42`
 * forbids for the text-send path.
 *
 * Required behaviour: a deliver exception (port throw or store failure)
 * finalizes the row FAILED/UNKNOWN and logs the exception category; a
 * vanished port finalizes the queued message with a failure category
 * instead of a silent return. The retry path must do the same (never
 * leave the row backend in SENDING after a failed retry delivery).
 *
 * Written as the repro of #804; do not silence them, fix the
 * finalization. Source pins (repo precedent:
 * InCallStrictErrorSurfaceTest) because `ProviderMessageService` depends
 * on the Android SQLite `VoipMessageRepository` and has no host-JVM
 * harness in this module. Note the core-level honesty underneath already
 * exists and is covered elsewhere (`ProviderMessageSyncTest`,
 * `ProviderSendAttemptsTest`); pinned here is only this service's shell.
 */
class ProviderMessageServiceFailureSurfaceTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/ProviderMessageService.kt"),
        File("app/src/main/java/org/evensteven/phone/messaging/ProviderMessageService.kt")
    ).first { it.exists() }.readText()

    private fun windowAfter(start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing window start: $start", from >= 0)
        val to = source.indexOf(end, from)
        assertTrue("missing window end: $end", to > from)
        return source.substring(from, to)
    }

    private fun deliverWindow(): String =
        windowAfter("private fun deliver(", "private fun outgoing(")

    @Test
    fun providerSendExceptionFinalizesMessageInsteadOfStuckSending() {
        val sendWindow = windowAfter("fun send(accountId: String", "fun retry(messageId: String)")
        assertTrue(
            "send(): a deliver() exception must be caught with its category logged, not discarded by runCatching",
            sendWindow.contains("onFailure") && sendWindow.contains("log(")
        )
        assertTrue(
            "send(): a deliver() exception must finalize the stored row (FAILED/UNKNOWN), not leave it SENDING forever",
            sendWindow.contains("attempts.run(id) { handOver -> deliver(stored, handOver) }")
        )

        val retryWindow = windowAfter("fun retry(messageId: String)", "fun forget(")
        assertTrue(
            "retry(): a deliver() exception must be caught with its category logged, not discarded by runCatching",
            retryWindow.contains("onFailure") && retryWindow.contains("log(")
        )
        assertTrue(
            "retry(): a deliver() exception must finalize the retried row (FAILED/UNKNOWN), not leave it SENDING forever",
            retryWindow.contains("attempts.run(messageId) { handOver -> deliver(message, handOver) }")
        )
    }

    @Test
    fun vanishedPortFinalizesQueuedMessage() {
        val window = deliverWindow()
        val portLookup = window.indexOf("cachedPortOf(message.accountId)")
        assertTrue("deliver(): port lookup missing", portLookup >= 0)
        val afterLookup = window.substring(portLookup)
        assertTrue(
            "deliver(): a vanished port (portOf == null) must finalize the queued message with a failure status, not silently return",
            afterLookup.contains("updateStatus")
        )
        assertTrue(
            "deliver(): a vanished port must log its failure category, not silently return",
            afterLookup.contains("log(")
        )
    }

    /** #925: the rules are tested in MailboxPlaceTest and ProviderMessageSyncTest; this is their only wiring. */
    @Test
    fun syncOpensTheMailboxPlaceFirstAndAnnouncesStoredTexts() {
        val sync = windowAfter("private fun sync(accountId", "private inner class Store(")
        val opened = sync.indexOf(".openedAs(mailbox)")
        val saved = sync.indexOf("repository.saveMailboxPlace(accountId, place)")
        assertTrue("sync(): the place must be opened, then saved, before the pass reads its cursor", opened >= 0 && saved > opened)
        assertTrue("sync(): the pass must come after the saved place", sync.indexOf("ProviderMessageSync(port") > saved)
        assertTrue(
            "announce(): a stored text must reach onIncoming",
            windowAfter("override fun announce(", "override fun otherNumberSeen(").contains("let(onIncoming)")
        )
    }
}
