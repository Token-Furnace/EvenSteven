package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 BT->earpiece switch-storm pins (source-order style of
 * BluetoothRouteReacquireWiringTest).
 *
 * Defect (S20 log sw-C-earlow): switching Bluetooth -> earpiece logged
 * "EARPIECE ... state=CONFIRMED" while Android's comm device was still
 * Bluetooth (describe() compares only the selected SDK device with the
 * request), a second clearCommunicationDevice landed ~50ms after the
 * first apply while the platform switch was still settling, and the
 * player stream then disconnect/reopened every ~100ms. Pins:
 *  - the success-branch log never prints the matched/CONFIRMED
 *    describe() shape when the comm device disagrees with the applied
 *    device (either direction);
 *  - a repeat release-clear inside RELEASE_CLEAR_BACKOFF_MS is
 *    suppressed before any clearCommunicationDevice call, the attempt
 *    is stamped before clearing, and per-call backoff state is
 *    dropped at call end.
 * Pure backoff edges live in BluetoothAudioRoutePolicyTest (sip-api).
 * Device proof (switch settles once, no reopen loop) owed on S20.
 */
class BluetoothEarpieceSwitchWiringTest {

    private val engine: String = listOf(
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

    @Test
    fun honestLog_neverConfirmsWhenCommDeviceDisagrees() {
        assertTrue(
            "success branch must evaluate comm-device agreement for the applied device",
            applyFn.contains(
                "BluetoothAudioRoutePolicy.commDeviceMatchesRoute(appliedIsBluetooth, commDeviceIsBluetooth)"
            )
        )
        // Both branches gate on the applied-device comparison: reverting
        // only the success branch to the old Bluetooth-only shape must
        // fail here even though the fallback branch's tokens remain.
        val commMatchCalls = applyFn
            .split("commDeviceMatchesRoute(appliedIsBluetooth, commDeviceIsBluetooth)")
            .size - 1
        assertTrue(
            "both apply branches must evaluate comm-device agreement (found $commMatchCalls)",
            commMatchCalls >= 2
        )
        assertBefore(
            applyFn,
            "!commMatches",
            "describe(route = route, outputType = toAudioDeviceKind(output.type)",
            "the matched/CONFIRMED describe() shape must be unreachable when the comm device disagrees"
        )
        assertTrue(
            "the mismatch branch must log the still-active Bluetooth comm device",
            applyFn.contains("bluetooth comm device still active")
        )
    }

    @Test
    fun releaseClear_backoffSuppressedBeforeClearAndStamped() {
        val releaseFn = body(
            engine,
            "private fun releaseBluetoothCommDeviceIfNeeded(",
            "\n    /**\n     * Additive #56 publishing"
        )
        assertBefore(
            releaseFn,
            "decideReleaseClear(",
            "clearCommunicationDevice()",
            "a settling release must suppress the repeat clear before any platform call"
        )
        assertTrue(
            "a STUCK real clear must arm the timer retry (acceptance 1.2)",
            releaseFn.contains("Release.STUCK") &&
                releaseFn.contains("scheduleBluetoothReleaseRetry(")
        )
        assertTrue(
            "a suppressed repeat must log its skip (one category line)",
            releaseFn.contains("bluetooth comm device release skipped: recent attempt still settling")
        )
        assertBefore(
            releaseFn,
            "bluetoothReleaseAttemptedAtByKey[key] = nowMs",
            "clearCommunicationDevice()",
            "the attempt must be stamped before clearing"
        )
        assertTrue(
            "a completed release must rearm the backoff",
            releaseFn.contains(
                "if (release == BluetoothAudioRoutePolicy.Release.RELEASED && key != null) {\n            bluetoothReleaseAttemptedAtByKey.remove(key)"
            )
        )
        assertTrue(
            "the episode budget must gate the clear decision",
            releaseFn.contains("releaseClearBudgetExhausted(attemptsInEpisode)")
        )
        assertTrue(
            "window suppression must arm the timer retry (acceptance 1.2)",
            releaseFn.contains(
                "triggered = action == BluetoothAudioRoutePolicy.ReleaseClearAction.SUPPRESS_WINDOW"
            )
        )
        assertTrue(
            "every real clear must spend one episode attempt",
            releaseFn.contains("bluetoothReleaseAttemptsByKey[key] = attemptsInEpisode + 1")
        )
        assertTrue(
            "a window-suppressed clear must arm its own timer retry (acceptance 1.2)",
            releaseFn.contains("shouldScheduleReleaseRetry(") &&
                releaseFn.contains("bluetoothReleaseRetryByKey[key] = task") &&
                releaseFn.contains("mainHandler.postDelayed(task, BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS)")
        )
    }

    @Test
    fun releaseBudget_rearmedOnBluetoothCycleAndDroppedAtCallEnd() {
        val setCycleFn = body(
            engine,
            "private fun setBluetoothCycle(key: String?, cycle: BluetoothAudioRoutePolicy.Cycle) {",
            "\n    /**\n     * Fresh BLUETOOTH_CONNECT"
        )
        assertTrue(
            "re-entering Bluetooth must reset the release budget and backoff",
            setCycleFn.contains(
                "if (cycle == BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH && key != null) {\n            bluetoothReleaseAttemptedAtByKey.remove(key)\n            bluetoothReleaseAttemptsByKey.remove(key)"
            )
        )
        val finishFn = body(
            engine,
            "private fun finishCall(key: String, reason: String) {",
            "\n    private fun keyOf("
        )
        assertBefore(
            finishFn,
            "bluetoothReleaseAttemptsByKey.remove(key)",
            "listener.onCallEnded(key, reason)",
            "per-call release attempts must be dropped before the ended event"
        )
    }

    @Test
    fun volumeWorkaround_noDeadDisableCallInPinnedLib() {
        // #831 defect 2: the pinned 5.4.129 library has no
        // disableVolumeWorkaround switch (verified on device: the method
        // is absent from MediastreamerAndroidContext in our AAR and the
        // config key is unread). Pin the absence so a blind re-add of
        // dead disable calls fails loudly; the real fix route (SDK patch
        // or app-side restore) is tracked separately on #831.
        assertFalse(
            "pinned lib has no volume-workaround switch; do not call a missing method",
            engine.contains(".disableVolumeWorkaround(true)") ||
                engine.contains("getMethod(\"disableVolumeWorkaround\"")
        )
        assertFalse(
            "pinned lib never reads this config key; setting it only pretends",
            engine.contains("setBool(\"sound\", \"android_disable_volume_workaround\"")
        )
    }

    @Test
    fun volumeRestore_removed_appNeverWritesStreamVolumes() {
        // #831 defect 2 OPEN (s20-coord device proof on build
        // 605e64af): the app-side snapshot/restore was REMOVED — a
        // snapshot taken between the SDK hack's ±1 up/down steps
        // baked in the mid-flight level and the "restore" wrote it
        // (Bluetooth 3 -> 5, 1 of 6 BT calls), and the stream-6 write
        // overwrote a level the Bluetooth stack had just set. The
        // engine must never write stream volumes on this path again;
        // the fix belongs at source in the SDK (pinned lib has no
        // disable switch). Defect 2 stays open, drift unchanged.
        assertFalse(
            "engine must not snapshot stream volumes (defect 2 open)",
            engine.contains("snapshotStreamVolumes")
        )
        assertFalse(
            "engine must not write stream volumes (no stream-6 overwrite)",
            engine.contains("setStreamVolume")
        )
        assertFalse(
            "engine must not schedule volume restore checks",
            engine.contains("scheduleStreamVolumeRestoreCheck")
        )
    }

    @Test
    fun backoffState_droppedAtCallEnd() {
        val finishFn = body(
            engine,
            "private fun finishCall(key: String, reason: String) {",
            "\n    private fun keyOf("
        )
        assertBefore(
            finishFn,
            "bluetoothReleaseAttemptedAtByKey.remove(key)",
            "listener.onCallEnded(key, reason)",
            "per-call backoff state must be dropped before the ended event"
        )
    }

    @Test
    fun newerRouteRequest_cancelsStaleDelayedRetries() {
        assertBefore(
            body(engine, "override fun setAudioRoute(", "private fun cancelStaleRouteRetries("),
            "cancelStaleRouteRetries(",
            "applyAudioRoute(key, route, mayRetry = true)",
            "stale retries dropped before the newer request applies"
        )
        assertTrue(engine.contains("requestedRouteRetryByKey[key] = route to task"))
    }
}
