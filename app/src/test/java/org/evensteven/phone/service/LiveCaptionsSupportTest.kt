package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure hardware-support state machine (#834): unknown until the
 * check finishes, known unsupported at once without the engine / arm64
 * / chip row, and the probe runs exactly once off the cheap gates.
 */
class LiveCaptionsSupportTest {

    private fun holder(initial: LiveCaptionsSupport.State = LiveCaptionsSupport.State.UNKNOWN) =
        LiveCaptionsSupport.Holder(initial)

    @Test
    fun initialState_buildWithoutEngineIsKnownUnsupported_buildWithEngineIsUnknown() {
        assertEquals(
            LiveCaptionsSupport.State.UNSUPPORTED,
            LiveCaptionsSupport.initialState(engineBundled = false),
        )
        assertEquals(
            LiveCaptionsSupport.State.UNKNOWN,
            LiveCaptionsSupport.initialState(engineBundled = true),
        )
    }

    @Test
    fun unknownIsNotSupported_supportedIs_supportedThenUnsupportedIsNot() {
        val holder = holder()
        assertFalse(holder.supported())
        holder.publish(LiveCaptionsSupport.State.SUPPORTED)
        assertTrue(holder.supported())
        assertEquals(LiveCaptionsSupport.State.SUPPORTED, holder.state.value)
        holder.publish(LiveCaptionsSupport.State.UNSUPPORTED)
        assertFalse(holder.supported())
    }

    @Test
    fun cheapGateFailuresAreKnownUnsupportedAndNeverProbe() {
        var probeCalls = 0
        var starterCalls = 0
        val starter: (() -> Unit) -> Unit = { starterCalls++; it() }
        val check: () -> LiveCaptionsSupport.State = { probeCalls++; LiveCaptionsSupport.State.SUPPORTED }

        for ((engine, arm64, chip) in listOf(
            Triple(false, true, true),
            Triple(true, false, true),
            Triple(true, true, false),
        )) {
            val holder = holder()
            holder.startCheck(engine, arm64, chip, starter, check)
            assertEquals(LiveCaptionsSupport.State.UNSUPPORTED, holder.state.value)
            assertFalse(holder.supported())
        }
        assertEquals(0, probeCalls)
        assertEquals(0, starterCalls)
    }

    @Test
    fun passingCheapGatesStayUnknownUntilTheProbeLands() {
        var pending: (() -> Unit)? = null
        val holder = holder()
        holder.startCheck(
            engineBundled = true,
            arm64 = true,
            chipInTable = true,
            starter = { pending = it },
            check = { LiveCaptionsSupport.State.SUPPORTED },
        )

        assertEquals(LiveCaptionsSupport.State.UNKNOWN, holder.state.value)
        assertFalse(holder.supported())

        pending?.invoke()
        assertEquals(LiveCaptionsSupport.State.SUPPORTED, holder.state.value)
        assertTrue(holder.supported())
    }

    @Test
    fun secondStartNeverProbesAgain() {
        var probeCalls = 0
        val holder = holder()
        val starter: (() -> Unit) -> Unit = { it() }
        repeat(3) {
            holder.startCheck(true, true, true, starter) {
                probeCalls++
                LiveCaptionsSupport.State.SUPPORTED
            }
        }
        assertEquals(1, probeCalls)
        assertTrue(holder.supported())
    }

    @Test
    fun aThrowingCheckStaysUnknownNeverACrash() {
        val holder = holder()
        holder.startCheck(true, true, true, { it() }) { throw IllegalStateException("scripted") }
        assertEquals(LiveCaptionsSupport.State.UNKNOWN, holder.state.value)
    }

    @Test
    fun benchmarkNotPassed_staysUntilTheUserHasSeenIt() {
        val holder = LiveCaptionsSupport.Holder(LiveCaptionsSupport.State.UNKNOWN)
        assertEquals(false, holder.benchmarkNotPassed.value)
        holder.reportBenchmarkNotPassed()
        holder.publish(LiveCaptionsSupport.State.UNSUPPORTED)
        assertEquals(true, holder.benchmarkNotPassed.value)
        holder.benchmarkNoticeSeen()
        assertEquals(false, holder.benchmarkNotPassed.value)
    }

    @Test
    fun benchmarkNotPassed_unseenSurvivesARestart_andEachChangeIsStored() {
        val stored = mutableListOf<Boolean>()
        val holder = LiveCaptionsSupport.Holder(LiveCaptionsSupport.State.UNKNOWN)
        holder.keepNotice(pending = true) { stored += it }
        assertEquals(true, holder.benchmarkNotPassed.value)
        holder.benchmarkNoticeSeen()
        holder.benchmarkNoticeSeen()
        holder.reportBenchmarkNotPassed()
        assertEquals(listOf(false, true), stored)
    }

    @Test
    fun benchmarkNotPassed_isDroppedWhenALaterCheckPasses() {
        val holder = LiveCaptionsSupport.Holder(LiveCaptionsSupport.State.UNKNOWN)
        holder.reportBenchmarkNotPassed()
        holder.publish(LiveCaptionsSupport.State.SUPPORTED)
        assertEquals(false, holder.benchmarkNotPassed.value)
    }
}
