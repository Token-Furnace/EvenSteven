package org.evensteven.phone.report

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One report the user chose to send. [outcome] is null while it is under way. */
data class ReportAttempt(val submissionId: String, val text: String, val outcome: ReportOutcome?)

/**
 * Issue #828: remembers the last report sent, so that rotating the phone or
 * closing the dialog loses neither the answer nor the submission ID. It lives in
 * memory only, and starts nothing by itself: every attempt is one tap.
 */
class ReportSending(private val scope: CoroutineScope) {
    private val current = MutableStateFlow<ReportAttempt?>(null)
    val attempt: StateFlow<ReportAttempt?> = current.asStateFlow()

    /**
     * Sends [text] with [deliver], unless a report is under way or this one was
     * accepted. [earlier] is the last attempt the screen knows about; with the same
     * text it is repeated under the same ID, any other text gets a new one.
     */
    fun send(text: String, earlier: ReportAttempt?, deliver: (submissionId: String, text: String) -> ReportOutcome) {
        val before = current.value
        if (before != null && before.outcome == null) return
        val repeated = earlier?.takeIf { it.text == text }
        if (repeated?.outcome is ReportOutcome.Accepted) return
        val next = ReportAttempt(repeated?.submissionId ?: UUID.randomUUID().toString(), text, null)
        if (!current.compareAndSet(before, next)) return
        scope.launch {
            val outcome = try {
                deliver(next.submissionId, text)
            } catch (_: Exception) { // never leave the screen on "Sending"
                ReportOutcome.Unknown(ReportOutcome.Reason.REFUSED)
            }
            current.value = next.copy(outcome = combine(repeated?.outcome, outcome))
        }
    }

    /** A failed repeat says nothing about the first try, which may have been stored. */
    private fun combine(earlier: ReportOutcome?, now: ReportOutcome) =
        if (earlier is ReportOutcome.Unknown && now is ReportOutcome.Failed) ReportOutcome.Unknown(now.reason) else now

    companion object {
        val shared = ReportSending(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }
}
