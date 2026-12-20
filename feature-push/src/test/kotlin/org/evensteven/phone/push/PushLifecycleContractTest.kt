package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contract test for the [PushLifecycle] push-drive interface (#19 adoption).
 *
 * Core-path callers (SipForegroundService and the settings UI) drive push
 * through this contract instead of reaching into PushNotificationManager, so
 * the contract must carry every operation they need. This suite pins the
 * lifecycle shape any implementation must preserve, running against a
 * recording fake exactly as the service calls it: a terminal in-service
 * startForeground failure reported after the service's own retries are
 * exhausted must reach the lifecycle without the caller touching the
 * manager.
 */
class PushLifecycleContractTest {

    private class RecordingLifecycle : PushLifecycle {
        val calls = mutableListOf<String>()

        override fun startOrUpdate() {
            calls += "startOrUpdate"
        }

        override fun stop() {
            calls += "stop"
        }

        override fun onNetworkAvailable() {
            calls += "onNetworkAvailable"
        }

        override fun onSipForegroundStartFailed() {
            calls += "onSipForegroundStartFailed"
        }

        override fun isDirectPushActive(): Boolean = false

        override fun keepsServiceAlive(): Boolean = false
    }

    @Test
    fun lifecycleContract_carriesEveryOperationTheServiceDrives() {
        val lifecycle: PushLifecycle = RecordingLifecycle()

        lifecycle.startOrUpdate()
        lifecycle.stop()
        lifecycle.onNetworkAvailable()
        // SipForegroundService reports the terminal failure through the
        // lifecycle after its own retries are exhausted (runCatching at the
        // call site, same shape here).
        val caught = runCatching { lifecycle.onSipForegroundStartFailed() }
        assert(caught.isSuccess) { "onSipForegroundStartFailed must be callable on PushLifecycle" }
        lifecycle.isDirectPushActive()
        lifecycle.keepsServiceAlive()

        val recording = lifecycle as RecordingLifecycle
        assertEquals(
            listOf(
                "startOrUpdate",
                "stop",
                "onNetworkAvailable",
                "onSipForegroundStartFailed",
            ),
            recording.calls
        )
    }

    @Test
    fun lifecycleContract_onSipForegroundStartFailedIsIndependentOfStartOrUpdate() {
        val lifecycle: PushLifecycle = RecordingLifecycle()
        lifecycle.onSipForegroundStartFailed()
        val recording = lifecycle as RecordingLifecycle
        assertEquals(listOf("onSipForegroundStartFailed"), recording.calls)
    }
}
