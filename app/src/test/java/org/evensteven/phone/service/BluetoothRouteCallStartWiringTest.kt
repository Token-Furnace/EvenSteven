package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 D4 call-start Bluetooth race wiring pins (source-order style of
 * BluetoothRouteReacquireWiringTest).
 *
 * The pure decision table lives in BluetoothAudioRouteCallStartPolicyTest
 * (sip-api). These pins fail loudly if the engine stops:
 *  - reading the comm-device observation BEFORE the SDK applies its output
 *    and feeding it (with the D1 cycle rule) into the single shared
 *    re-assert call site;
 *  - re-triggering a dead-comm Bluetooth apply from onAudioDeviceChanged
 *    only through the guarded, posted, bounded-attempt schedule helper
 *    (live owned current call, applied-Bluetooth cycle, no pending BT
 *    retry, comm device re-read inside the posted block, BLUETOOTH_CONNECT
 *    granted, no shutdown) — never a bare in-callback re-apply that could
 *    storm or bypass the #56 slice-7 permission gate;
 *  - #831-followup P1/P2: the claim is taken before the post and released
 *    in `finally` (episode count retained as the bound, not a stale
 *    one-shot entry), no comm-device decision is made at callback time,
 *    and the API 31+ comm-device listener is registered in init,
 *    unregistered in shutdown, and only forwards to the same guarded seam.
 */
class BluetoothRouteCallStartWiringTest {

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

    private val applyFn: String by lazy {
        body(
            engine,
            "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {",
            "\n    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */"
        )
    }

    private val deviceChangedCb: String by lazy {
        body(
            engine,
            "override fun onAudioDeviceChanged(core: Core, audioDevice: AudioDevice) {",
            "\n        override fun onMessageReceived"
        )
    }

    private val scheduleFn: String by lazy {
        body(
            engine,
            "private fun scheduleBluetoothDeadCommReapply(call: Call) {",
            "\n    /**\n     * #831 D1: re-establish"
        )
    }

    // ------------------------------------------------------------ apply path

    @Test
    fun d4_commObservationReadBeforeSdkApplyAndFeedsDecision() {
        assertBefore(
            applyFn,
            "bluetoothCommDeviceActive()",
            "call.outputAudioDevice =",
            "the D4 comm-device observation must be read before the SDK applies its output"
        )
        assertBefore(
            applyFn,
            "bluetoothCommDeviceActive()",
            "shouldReassertCommunicationDeviceWhenCommNotBluetooth(",
            "the observation must feed the D4 decision"
        )
        assertBefore(
            applyFn,
            "shouldReassertCommunicationDeviceWhenCommNotBluetooth(",
            "call.outputAudioDevice =",
            "the D4 decision must precede every SDK apply"
        )
        assertBefore(
            applyFn,
            "shouldReassertCommunicationDeviceWhenCommNotBluetooth(",
            "core.outputAudioDevice =",
            "the D4 decision must precede the core (no-call) apply too"
        )
    }

    @Test
    fun d4_singleSharedReassertCallSite() {
        // D1 (cycle) and D4 (observation) share one re-assert call site, so
        // a call-start race cannot clear+set the comm device twice per apply.
        val first = applyFn.indexOf("reassertBluetoothCommunicationDevice()")
        val last = applyFn.lastIndexOf("reassertBluetoothCommunicationDevice()")
        assertTrue("engine must re-assert the comm device", first >= 0)
        assertTrue("D1+D4 must share one re-assert call site (OR), not two", first == last)
        assertBefore(
            applyFn,
            "reassertBluetoothCommunicationDevice()",
            "call.outputAudioDevice =",
            "re-assert must open SCO before the SDK stream restart"
        )
    }

    // --------------------------------------------------------- callback seam

    @Test
    fun d4_callbackKeepsUiForwardAndClosedShutdownGuardsFirst() {
        assertBefore(
            deviceChangedCb,
            "if (closedFlag || shutdownInProgress) return",
            "scheduleBluetoothDeadCommReapply(call)",
            "shutdown/teardown must drop the event before any healing"
        )
        assertTrue(
            "existing available-routes UI refresh must be kept",
            deviceChangedCb.contains("listener.onAudioDevicesChanged()")
        )
        assertTrue(
            "the key must be derived from the current call at event time",
            deviceChangedCb.contains("core.currentCall")
        )
        assertFalse(
            "no bare in-callback re-apply (re-entrancy/self-echo storm); posting is the helper's job",
            deviceChangedCb.contains("applyAudioRoute(")
        )
    }

    @Test
    fun d4_scheduleHelperGuardsPrecedePostedReapply() {
        assertBefore(
            scheduleFn,
            "bluetoothDeadCommReapplyBookkeeping.tryClaim(key)",
            "mainHandler.post",
            "the attempt must be claimed before posting"
        )
        assertBefore(
            scheduleFn,
            "mainHandler.post",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "the re-apply must run posted on the main handler, never nested in the SDK callback"
        )
        // Liveness/identity guards (copied discipline of the BT-retry
        // Runnable) must precede the re-apply INSIDE the posted block:
        // most guards also exist pre-post, so assertions must be scoped
        // to the substring after mainHandler.post — a whole-function
        // first-match indexOf would bind to the pre-post occurrence and
        // stay green if an in-post recheck were deleted (ccpump #848 r1).
        // The pre-post copies are pinned separately below so neither
        // half of the double-check can silently disappear.
        val posted = scheduleFn.substringAfter("mainHandler.post")
        assertBefore(posted, "key in endedKeys", "applyAudioRoute(", "in-post ended-call guard")
        assertBefore(posted, "calls[key] !== call", "applyAudioRoute(", "in-post call-identity guard")
        assertBefore(posted, "core.currentCall", "applyAudioRoute(", "in-post current-call guard")
        assertBefore(
            posted,
            "Cycle.ON_BLUETOOTH",
            "applyAudioRoute(",
            "in-post applied-route-is-Bluetooth (cycle) guard must precede the re-apply"
        )
        assertBefore(
            posted,
            "pendingBluetoothRetry?.first == key",
            "applyAudioRoute(",
            "in-post: a pending BT retry for this key heals instead of this re-apply"
        )
        assertBefore(
            posted,
            "bluetoothCommDeviceActive()",
            "applyAudioRoute(",
            "in-post comm-not-Bluetooth guard must precede the re-apply"
        )
        assertBefore(
            posted,
            "bluetoothConnectGrantedForReassert()",
            "applyAudioRoute(",
            "in-post BLUETOOTH_CONNECT permission guard must precede the re-apply (slice-7 invariant)"
        )
        // Event-time (pre-post) copies of the same guards: pinned in the
        // substring before mainHandler.post so deleting either half of
        // the double-check fails here. The comm-device read is the one
        // deliberate exception (P2 below): it must NOT decide pre-post.
        val prePost = scheduleFn.substringBefore("mainHandler.post")
        for (guard in listOf(
            "key in endedKeys",
            "calls[key] !== call",
            "Cycle.ON_BLUETOOTH",
            "pendingBluetoothRetry?.first == key",
            "bluetoothConnectGrantedForReassert()"
        )) {
            assertTrue(
                "event-time (pre-post) guard must precede the post: $guard",
                prePost.contains(guard)
            )
        }
        assertTrue(
            "the re-apply must request Bluetooth with mayRetry=false (no timer loop)",
            scheduleFn.contains("applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)")
        )
    }

    @Test
    fun p2_noCommDecisionAtCallbackTime_commReadOnlyInsidePostedBlock() {
        // Proven race: a callback reading comm=Bluetooth before the clear
        // lands used to rearm-and-return, and no later callback re-drove
        // the re-apply. The callback must now only claim+post; the comm
        // read and the episode reset on a Bluetooth observation happen
        // exclusively inside the posted block, before any re-apply.
        val prePost = scheduleFn.substringBefore("mainHandler.post")
        assertFalse(
            "no comm-device read may decide (or rearm-and-return) at callback time",
            prePost.contains("bluetoothCommDeviceActive()")
        )
        val posted = scheduleFn.substringAfter("mainHandler.post")
        assertBefore(
            posted,
            "bluetoothCommDeviceActive()",
            "applyAudioRoute(",
            "in-post comm re-read must precede the re-apply"
        )
        assertBefore(
            posted,
            "bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)",
            "applyAudioRoute(",
            "a Bluetooth observation inside the posted block ends the episode before any re-apply"
        )
    }

    @Test
    fun p1_finishedAttemptReleasesClaimAfterApply_countRetainedAsBound() {
        // Proven hole: the old set entry survived a finished posted
        // re-apply that ended comm-non-Bluetooth + cycle-ON, silently
        // skipping the next distinct callback. The claim must now be
        // released in `finally` AFTER the apply (episode count retained
        // by recordAttempt as the storm bound — sequence-proven in
        // BluetoothDeadCommReapplyBookkeepingTest, sip-api).
        val posted = scheduleFn.substringAfter("mainHandler.post")
        assertBefore(
            posted,
            "bluetoothDeadCommReapplyBookkeeping.recordAttempt(key)",
            "applyAudioRoute(",
            "an applied attempt must be counted before it runs"
        )
        assertBefore(
            posted,
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "bluetoothDeadCommReapplyBookkeeping.finishClaim(key)",
            "the in-flight claim must be released when the posted attempt finishes"
        )
        assertTrue(
            "claim release must run in finally so guard skips also release it",
            posted.contains("finally")
        )
    }

    @Test
    fun d4_episodeResetOnLeaveBluetoothAndCallEndCleanup() {
        val setCycleFn = body(
            engine,
            "private fun setBluetoothCycle(key: String?, cycle: BluetoothAudioRoutePolicy.Cycle) {",
            "\n    /**\n     * Fresh BLUETOOTH_CONNECT"
        )
        assertTrue(
            "leaving the applied-Bluetooth state must end the episode (fresh budget)",
            setCycleFn.contains("bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)")
        )
        val finishFn = body(
            engine,
            "private fun finishCall(key: String, reason: String) {",
            "\n    private fun keyOf("
        )
        assertBefore(
            finishFn,
            "bluetoothDeadCommReapplyBookkeeping.resetEpisode(key)",
            "listener.onCallEnded(key, reason)",
            "per-call D4 state must be dropped before the ended event so a stale event cannot resurrect the route"
        )
    }

    @Test
    fun p2_commListenerRegisteredInInitAndUnregisteredInShutdownFailClosed() {
        // API 31+ listener (verified in the API 35 android.jar): registered
        // from init, removed in shutdown before the core is torn down, both
        // runCatching fail-closed, and guarded to API 31+. The body only
        // forwards to the guarded schedule seam: no direct apply, no
        // setCommunicationDevice, no audio side effect of its own.
        val registerFn = body(
            engine,
            "private fun registerBluetoothCommDeviceListener() {",
            "\n    private fun unregisterBluetoothCommDeviceListener() {"
        )
        assertBefore(
            registerFn,
            "Build.VERSION_CODES.S",
            "addOnCommunicationDeviceChangedListener(",
            "registration must be API 31+ gated before touching the listener API"
        )
        assertBefore(
            registerFn,
            "runCatching",
            "addOnCommunicationDeviceChangedListener(",
            "registration must fail closed (runCatching) rather than break engine start"
        )
        assertTrue(
            "registration must use the guarded main-thread executor seam",
            registerFn.contains("mainExecutorCompat, listener")
        )
        assertTrue(
            "the listener must forward to the guarded dead-comm schedule seam",
            registerFn.contains("scheduleBluetoothDeadCommReapply(it)")
        )
        assertFalse(
            "the listener must never apply a route directly (no audio side effects)",
            registerFn.contains("applyAudioRoute(") || registerFn.contains("setCommunicationDevice(")
        )
        assertTrue(
            "the executor seam must post onto the main handler",
            engine.contains("Executor { command -> mainHandler.post(command) }")
        )

        val unregisterFn = body(
            engine,
            "private fun unregisterBluetoothCommDeviceListener() {",
            "\n    // Issue #46 terminal-close state."
        )
        assertBefore(
            unregisterFn,
            "Build.VERSION_CODES.S",
            "removeOnCommunicationDeviceChangedListener(",
            "teardown must be API 31+ gated before touching the listener API"
        )
        assertBefore(
            unregisterFn,
            "runCatching",
            "removeOnCommunicationDeviceChangedListener(",
            "teardown must fail closed (runCatching) rather than break shutdown"
        )

        assertTrue(
            "init must register the comm-device listener before core.start()",
            engine.contains("registerBluetoothCommDeviceListener()\n        core.start()")
        )

        val shutdownFn = body(
            engine,
            "override fun shutdown(): Boolean {",
            "\n    private fun addAccount("
        )
        assertBefore(
            shutdownFn,
            "unregisterBluetoothCommDeviceListener()",
            "core.terminateAllCalls()",
            "the comm-device listener must be removed before call termination can fire it"
        )
        assertBefore(
            shutdownFn,
            "unregisterBluetoothCommDeviceListener()",
            "closedFlag = true",
            "the comm-device listener must be removed before the terminal flag is set"
        )
    }

    @Test
    fun d4_reassertReChecksBluetoothConnectPermission() {
        val reassertFn = body(
            engine,
            "private fun reassertBluetoothCommunicationDevice(): Boolean {",
            "\n    /**"
        )
        assertBefore(
            reassertFn,
            "bluetoothConnectGrantedForReassert()",
            "setCommunicationDevice(sco)",
            "re-assert must never drive setCommunicationDevice without BLUETOOTH_CONNECT on API 31+"
        )
    }

    @Test
    fun d4_siblingListUpdatedCallbackDoesNotReapply() {
        val listUpdated = body(
            engine,
            "override fun onAudioDevicesListUpdated(core: Core) {",
            "\n        override fun onAudioDeviceChanged"
        )
        assertFalse(
            "the dead-comm re-apply lives only in onAudioDeviceChanged, not the list-updated sibling",
            listUpdated.contains("applyAudioRoute(") || listUpdated.contains("scheduleBluetoothDeadCommReapply(")
        )
    }
}
