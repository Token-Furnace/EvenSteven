package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 DEFECT REPRO (proposed test 3 in the lead hunt, suspects S3/S4):
 * the carrier branch of both MainActivity send handlers runs
 * `CarrierSmsHistoryHolder.send(...)` on a background thread, DISCARDS its
 * `VoipMessageSendResult`, and immediately returns an optimistic
 * `Dispatched("carrier-pending", ...)`. A synchronous carrier send failure
 * (role not held, divide_failed, no_sms_manager, gate refused, rollup
 * failure) therefore never reaches the send-error channel: the composer
 * clears the draft as if dispatched, and the new-message dialog dismisses
 * and opens the thread as if sent. That is exactly the silent drop
 * `docs/SMS-ROLE-DUTIES.md:39` forbids ("silently dropping the intent
 * fails the duty") and breaks the catalogued surfaced-to-user contract
 * (`docs/remote-api/ui-catalog.md:613`: "stay open with error on Failed";
 * `:553`: "keep draft on failure").
 *
 * Required behaviour: the carrier send result is captured; a Failed result
 * propagates as `SendOutcome.Failed` (draft kept / dialog stays open with
 * the error text), and an optimistic dispatched return happens only on
 * dispatch-accepted evidence from the carrier stack.
 *
 * Written as the repro of #803; do not silence them, fix the wiring.
 * Source pins (repo precedent: InCallStrictErrorSurfaceTest) because
 * MainActivity needs an Android runtime and this module has no
 * Robolectric/Compose UI harness.
 */
class CarrierSendPropagationTest {

    private val main: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    /** The carrier-send window: from the `.send(app, subId, target, body)` call to the end of its branch. */
    private fun carrierBranchWindow(branchStart: String, branchEnd: String): String {
        val start = main.indexOf(branchStart)
        assertTrue("missing carrier branch start: $branchStart", start >= 0)
        val end = main.indexOf(branchEnd, start)
        assertTrue("missing carrier branch end: $branchEnd", end > start)
        return main.substring(start, end)
    }

    private fun assertSendResultCaptured(window: String, label: String) {
        val sendAt = window.indexOf(".send(app, subId, target, body)")
        assertTrue("$label: carrier send call missing", sendAt >= 0)
        // The send expression may span two lines ("Holder\n.send(...)"):
        // captured means the send line or the line directly above it
        // carries the assignment. A bare statement (today's shape) has
        // neither, however close an earlier unrelated `=` may sit.
        val lineStart = window.lastIndexOf("\n", sendAt)
        val sendLine = if (lineStart >= 0) window.substring(lineStart, sendAt) else ""
        val prevLineStart = if (lineStart > 0) window.lastIndexOf("\n", lineStart - 1) else -1
        val prevLine = if (lineStart > 0) {
            window.substring(prevLineStart + 1, lineStart)
        } else {
            ""
        }
        assertTrue(
            "$label: the carrier send result must be captured (assigned), not discarded as a bare statement",
            sendLine.contains("=") || prevLine.contains("=")
        )
    }

    private fun assertFailurePropagates(window: String, label: String) {
        assertTrue(
            "$label: a carrier send failure must propagate as VoipMessageSendResult.Failed so the error text shows and the draft/dialog is kept",
            window.contains("VoipMessageSendResult.Failed")
        )
    }

    @Test
    fun threadComposerCarrierSendFailureSurfacesAsFailedNotOptimisticDispatch() {
        val window = carrierBranchWindow(
            branchStart = "} else if (isCarrier) {",
            branchEnd = "app.callCoordinator.sendSipMessage(accountId, target, body, displayName)",
        )
        assertSendResultCaptured(window, "thread composer carrier branch")
        assertFailurePropagates(window, "thread composer carrier branch")
    }

    @Test
    fun newMessageCarrierSendFailureSurfacesAsFailedNotOptimisticDispatch() {
        val window = carrierBranchWindow(
            branchStart = "if (accountId.startsWith(\"carrier:\")) {",
            branchEnd = "app.callCoordinator.sendSipMessage(accountId, target, body)",
        )
        assertSendResultCaptured(window, "new-message dialog carrier branch")
        assertFailurePropagates(window, "new-message dialog carrier branch")
    }

    @Test
    fun retryReturnsTheTextWhenItsFailedRowWasRemovedAndNothingWasSent() {
        val tab = listOf(
            File("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
        ).first { it.exists() }.readText()
        val retry = tab.substringAfter("onRetryMessage = retry@").substringBefore("shown.get()")
        assertTrue(
            "the retry removes the failed row, so every line type must settle with the text",
            retry.contains("ThreadUiEvent.SendSettled(item.body, res.seenFromThread(sentFrom, conversation.accountId).toSendOutcome())") &&
                !retry.contains("SendOutcomeReceived")
        )
    }
}
