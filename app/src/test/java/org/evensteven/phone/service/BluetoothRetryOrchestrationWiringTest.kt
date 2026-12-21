package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #56 Bluetooth-retry orchestration pins (source-order style of
 * BluetoothRouteReacquireWiringTest).
 *
 * The pure scheduling decision table lives in BluetoothRetryPolicyTest
 * (sip-api). What was unpinned until now is the Handler orchestration in
 * LinphoneEngine that makes "switch back during a retry" safe:
 *  - every new route request (user tap or Telecom echo, both via
 *    `setAudioRoute`) cancels a pending Bluetooth retry BEFORE applying,
 *    so a later user selection always wins over a queued retry;
 *  - the retry Runnable clears its slot first, re-guards
 *    liveness/identity/current-call as one ANDed conjunction, and
 *    re-applies Bluetooth exactly once with mayRetry=false;
 *  - hangup / call finish / shutdown cancel the pending retry.
 * Pins are deliberately exact (conjunction text, call shapes, adjacency)
 * where a looser marker would stay green under a weakening regression.
 * (Device Leg4-style proof remains the hardware complement; this is the
 * host alternative the #56 close-audit accepted.)
 */
class BluetoothRetryOrchestrationWiringTest {

    private val engine: String = listOf(
        // #22: LinphoneEngine lives in :engine-linphone now.
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    private val setRouteFn: String by lazy {
        body(
            engine,
            "override fun setAudioRoute(key: String?, route: AudioRoute) {",
            "\n    private fun cancelBluetoothRetry("
        )
    }

    private val cancelFn: String by lazy {
        body(
            engine,
            "private fun cancelBluetoothRetry(callKey: String? = null) {",
            "\n    private fun applyAudioRoute("
        )
    }

    private val applyFn: String by lazy {
        body(
            engine,
            "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {",
            "\n    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */"
        )
    }

    private val taskFn: String by lazy {
        // Anchored to the retry task's 16-space indent: three other
        // `val task = Runnable {` sites exist in this file (recovery,
        // keepalive, encryption-settle) and an unanchored search would
        // land on the first of them.
        body(
            engine,
            "\n                val task = Runnable {",
            "\n                pendingBluetoothRetry = key to task"
        )
    }

    @Test
    fun switchBackDuringRetry_newRequestCancelsPendingRetryBeforeRetryableApply() {
        // The switch-back invariant: setAudioRoute (the single entry for
        // both the user tap and the Telecom echo) cancels any pending
        // retry BEFORE applying the new route, so the queued retry can
        // never re-apply Bluetooth over a later Speaker/Phone selection.
        assertBefore(
            setRouteFn,
            "cancelBluetoothRetry()",
            "applyAudioRoute(key, route, mayRetry = true)",
            "a new route request must cancel the pending BT retry before the retryable apply"
        )
        assertFalse(
            "switch-back cancel must stay no-arg (cancels any key's pending retry)",
            setRouteFn.contains("cancelBluetoothRetry(key")
        )
        assertTrue(
            "cancel must sit directly before the apply, unconditional and unwrapped",
            setRouteFn.contains(
                "\n        cancelBluetoothRetry()\n        applyAudioRoute(key, route, mayRetry = true)\n    }"
            )
        )
    }

    @Test
    fun cancelSemantics_exactGuardsDequeueBeforeClear() {
        assertTrue(cancelFn.contains("val pending = pendingBluetoothRetry ?: return"))
        assertTrue(
            "keyed cancel cancels only matching; null callKey bypasses so no-arg cancels any",
            cancelFn.contains("if (callKey != null && pending.first != callKey) return")
        )
        assertBefore(
            cancelFn,
            "if (callKey != null && pending.first != callKey) return",
            "mainHandler.removeCallbacks(pending.second)",
            "non-matching keyed cancel must return before dequeue"
        )
        assertBefore(
            cancelFn,
            "mainHandler.removeCallbacks(pending.second)",
            "pendingBluetoothRetry = null",
            "cancel must dequeue the runnable before clearing the slot"
        )
    }

    @Test
    fun retryScheduling_gateArgsBeforePostAndKeyedSlotStoredFirst() {
        assertTrue(
            applyFn.contains(
                "val keyActive = key != null && call != null && key !in endedKeys &&\n" +
                    "                core.currentCall?.let(::keyOf) == key"
            )
        )
        assertTrue(
            applyFn.contains("BluetoothRetryPolicy.shouldScheduleRetry(route, mayRetry, keyActive) && key != null")
        )
        assertTrue(
            applyFn.contains("BluetoothRetryPolicy.retryDelayMs(scheduleNow, lastBluetoothDeviceRefresh)")
        )
        assertBefore(
            applyFn,
            "val keyActive = key != null",
            "BluetoothRetryPolicy.shouldScheduleRetry(route, mayRetry, keyActive)",
            "keyActive (live current call) must be computed before the schedule gate"
        )
        assertBefore(
            applyFn,
            "pendingBluetoothRetry = key to task",
            "mainHandler.postDelayed(task, delayMs)",
            "the pending slot must be stored (keyed) before posting"
        )
        assertBefore(
            applyFn,
            "BluetoothRetryPolicy.shouldScheduleRetry(route, mayRetry, keyActive)",
            "mainHandler.postDelayed(task, delayMs)",
            "the pure schedule decision must gate the delayed post"
        )
    }

    @Test
    fun retryRunnable_slotClearedFirstExactGuardConjunctionNonRetryableReapply() {
        assertBefore(
            taskFn,
            "pendingBluetoothRetry = null",
            "!closedFlag",
            "the slot must clear at Runnable start, before the guards (one-shot)"
        )
        assertTrue(
            "guard set must stay ANDed in source order (no weakening to ||, no dropped guard)",
            taskFn.contains(
                "!closedFlag && key !in endedKeys && calls[key] === call && " +
                    "core.currentCall?.let(::keyOf) == key"
            )
        )
        for (guard in listOf(
            "!closedFlag",
            "key !in endedKeys",
            "calls[key] === call",
            "core.currentCall?.let(::keyOf) == key"
        )) {
            assertBefore(
                taskFn,
                guard,
                "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
                "retry guard must precede the re-apply: $guard"
            )
        }
        assertTrue(
            taskFn.contains("applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)")
        )
        assertFalse(
            "the retry re-apply must never be retryable (would re-arm the loop)",
            taskFn.contains("mayRetry = true")
        )
    }

    @Test
    fun lifecycleCancels_hangupFinishAndShutdownExactlyAsWritten() {
        val hangupFn = body(
            engine,
            "override fun hangup(key: String): Boolean {",
            "\n    override fun reconcileEnd("
        )
        assertTrue(
            "an accepted hangup must cancel that call's pending BT retry (keyed, accepted-gated)",
            hangupFn.contains("if (accepted) cancelBluetoothRetry(key)")
        )
        val finishFn = body(
            engine,
            "private fun finishCall(key: String, reason: String) {",
            "\n    private fun keyOf("
        )
        assertTrue(
            "finishCall must cancel with the finishing call's key",
            finishFn.contains("cancelBluetoothRetry(key)")
        )
        assertFalse(
            "finishCall must not cancel any-key (that would kill another call's pending retry)",
            finishFn.contains("cancelBluetoothRetry()")
        )
        assertBefore(
            finishFn,
            "cancelBluetoothRetry(key)",
            "if (!endedKeys.add(key)) return",
            "cancel must precede the exactly-once tombstone early-return"
        )
        assertBefore(
            finishFn,
            "cancelBluetoothRetry(key)",
            "listener.onCallEnded(key, reason)",
            "call finish must cancel the pending retry before the ended event"
        )
        val shutdownFn = body(
            engine,
            "override fun shutdown(): Boolean {",
            "\n    private fun addAccount("
        )
        assertTrue(
            shutdownFn.contains("runCatching { cancelBluetoothRetry() }")
        )
        assertFalse(
            "shutdown cancel must stay no-arg (covers any still-queued retry)",
            shutdownFn.contains("cancelBluetoothRetry(key")
        )
        assertBefore(
            shutdownFn,
            "cancelBluetoothRetry()",
            "core.terminateAllCalls()",
            "pending retry must be cancelled before teardown terminates calls"
        )
        assertBefore(
            shutdownFn,
            "cancelBluetoothRetry()",
            "closedFlag = true",
            "pending retry must be cancelled before the terminal flag lands"
        )
    }
}
