package org.evensteven.phone.ui.seam

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.flow.MutableStateFlow
import org.evensteven.remotecontrol.RemoteControlSessionIndicatorState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hand-written fakes for the remote-control seams (#489), following
 * UiBoundaryFakeProviderExercisesTest: no mocking library; fakes record
 * calls and cover failure branches. Members are void by design; a failure
 * branch surfaces as the member's exception (screen rewiring stays a plain
 * call because the app impl keeps its runCatching inside).
 */
class SeamRemoteFakesTest {

    /**
     * Opaque Context double for seams that take one: unit tests cannot
     * construct android Context (stub constructor), and the fakes never
     * dereference it, so an instance allocated without its constructor is
     * enough to exercise the call shape.
     */
    private fun stubContext(): Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        @Suppress("UNCHECKED_CAST")
        return allocate.invoke(unsafe, ContextWrapper::class.java) as Context
    }

    // ---------- fake providers ----------

    /** Fake kill switch: records optIn/optOut, optional failure branches. */
    private class FakeRemoteControlKillSwitch(
        private val failOptIn: Boolean = false,
        private val failOptOut: Boolean = false,
    ) : RemoteControlKillSwitch {
        val optInContexts = mutableListOf<Context>()
        var optOutCalls = 0

        override fun optIn(context: Context) {
            optInContexts.add(context)
            if (failOptIn) throw IllegalStateException("optIn failed")
        }

        override fun optOut() {
            optOutCalls++
            if (failOptOut) throw IllegalStateException("optOut failed")
        }
    }

    /** Fake session seam: mutable indicator state, recorded enable/stopAll. */
    private class FakeRemoteControlSessionSeam(
        startEnabled: Boolean = false,
        private val failEnable: Boolean = false,
        private val failStopAll: Boolean = false,
    ) : RemoteControlSessionSeam {
        override val indicatorState =
            MutableStateFlow(RemoteControlSessionIndicatorState(isEnabled = startEnabled))
        var enableCalls = 0
        var stopAllCalls = 0

        override fun enable() {
            enableCalls++
            if (failEnable) throw IllegalStateException("enable failed")
            indicatorState.value = indicatorState.value.copy(isEnabled = true)
        }

        override fun stopAll() {
            stopAllCalls++
            if (failStopAll) throw IllegalStateException("stopAll failed")
            indicatorState.value = RemoteControlSessionIndicatorState()
        }
    }

    // ---------- kill switch: screen-shaped usage ----------

    @Test
    fun killSwitch_fakeRecordsOptInContextAndOptOut() {
        val killSwitch = FakeRemoteControlKillSwitch()
        killSwitch.optIn(stubContext())
        killSwitch.optOut()
        assertEquals(1, killSwitch.optInContexts.size)
        assertEquals(1, killSwitch.optOutCalls)
    }

    @Test
    fun killSwitch_failureBranchOptInThrowsPlainCall() {
        val killSwitch = FakeRemoteControlKillSwitch(failOptIn = true)
        val outcome = runCatching { killSwitch.optIn(stubContext()) }
        assertTrue(outcome.isFailure)
        assertEquals(1, killSwitch.optInContexts.size)
    }

    @Test
    fun killSwitch_failureBranchOptOutThrowsPlainCall() {
        val killSwitch = FakeRemoteControlKillSwitch(failOptOut = true)
        val outcome = runCatching { killSwitch.optOut() }
        assertTrue(outcome.isFailure)
        assertEquals(1, killSwitch.optOutCalls)
    }

    // ---------- session seam: screen-shaped usage ----------

    @Test
    fun sessionSeam_fakeIndicatorStateTogglesOnEnableStopAll() {
        val seam = FakeRemoteControlSessionSeam()
        assertFalse(seam.indicatorState.value.isEnabled)
        seam.enable()
        assertTrue(seam.indicatorState.value.isEnabled)
        seam.stopAll()
        assertFalse(seam.indicatorState.value.isEnabled)
        assertEquals(1, seam.enableCalls)
        assertEquals(1, seam.stopAllCalls)
    }

    @Test
    fun sessionSeam_fakeStartsEnabledWhenConfigured() {
        val seam = FakeRemoteControlSessionSeam(startEnabled = true)
        assertTrue(seam.indicatorState.value.isEnabled)
    }

    @Test
    fun sessionSeam_failureBranchEnableThrowsPlainCall() {
        val seam = FakeRemoteControlSessionSeam(failEnable = true)
        val outcome = runCatching { seam.enable() }
        assertTrue(outcome.isFailure)
        assertEquals(1, seam.enableCalls)
        assertFalse(seam.indicatorState.value.isEnabled)
    }

    @Test
    fun sessionSeam_failureBranchStopAllThrowsPlainCall() {
        val seam = FakeRemoteControlSessionSeam(startEnabled = true, failStopAll = true)
        val outcome = runCatching { seam.stopAll() }
        assertTrue(outcome.isFailure)
        assertEquals(1, seam.stopAllCalls)
    }
}
