package org.evensteven.phone.report

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One report the user chose to send. [outcome] is null while it is under way. */
data class ReportAttempt(val text: String, val outcome: ReportOutcome?)

/**
 * Issue #828: remembers the last report sent, so that rotating the phone or
 * closing the dialog does not lose the answer. It lives in memory only, and starts nothing by itself: every attempt is one tap.
 */
class ReportSending(private val scope: CoroutineScope) {
    private val current = MutableStateFlow<ReportAttempt?>(null)
    /** Texts that may have been stored although no receipt came back. */
    private val uncertain: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val attempt: StateFlow<ReportAttempt?> = current.asStateFlow()

    /**
     * Sends [text] with [deliver], unless a report is under way or this one was
     * accepted. [earlier] is the last attempt the screen knows about.
     */
    fun send(text: String, earlier: ReportAttempt?, deliver: (text: String) -> ReportOutcome) {
        val before = current.value
        if (before != null && before.outcome == null) return
        val repeated = earlier?.takeIf { it.text == text }
        if (repeated?.outcome is ReportOutcome.Accepted) return
        val next = ReportAttempt(text, null)
        if (!current.compareAndSet(before, next)) return
        if (repeated?.outcome is ReportOutcome.Unknown) uncertain += text
        scope.launch {
            val outcome = try {
                deliver(text)
            } catch (_: Exception) { // never leave the screen on "Sending"
                ReportOutcome.Unknown(ReportOutcome.Reason.REFUSED)
            }
            // A failed repeat says nothing about an earlier try, which may have been stored.
            val known = if (outcome is ReportOutcome.Failed && text in uncertain) ReportOutcome.Unknown(outcome.reason) else outcome
            if (known is ReportOutcome.Unknown) uncertain += text else uncertain -= text
            current.value = next.copy(outcome = known)
        }
    }

    companion object {
        val shared = ReportSending(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }
}
