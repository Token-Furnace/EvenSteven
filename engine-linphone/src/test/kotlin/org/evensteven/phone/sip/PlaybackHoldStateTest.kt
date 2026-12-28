package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 playback-hold state, run for real with a fake clock and gain sink
 * (the engine wiring pins cover call sites; these cover the semantics):
 * gain captured once by the first armed call, restored when the last
 * record goes, re-arm keeps the first start time, and an exception-path
 * release (arm -> throw -> release, as makeCall's catch does) leaves
 * the gain exactly as found.
 */
class PlaybackHoldStateTest {

    private var nowMs = 0L
    private var gainDb = 6f
    private val gainSets = mutableListOf<Float>()

    private val state = PlaybackHoldState(
        nowMs = { nowMs },
        getGainDb = { gainDb },
        setGainDb = { db -> gainDb = db; gainSets += db }
    )

    @Test
    fun armSilencesAndLastReleaseRestoresCapturedGain() {
        nowMs = 100
        assertTrue(state.arm("k1"))
        assertEquals(-80f, gainDb, 0.001f)
        // External gain change must not poison the captured value.
        gainDb = 3f
        nowMs = 200
        assertTrue(state.arm("k2"))
        assertEquals(-80f, gainDb, 0.001f)

        nowMs = 300
        assertEquals(200L, state.release("k1"))
        assertEquals(-80f, gainDb, 0.001f) // k2 still held: no restore yet

        nowMs = 450
        assertEquals(250L, state.release("k2"))
        assertEquals(6f, gainDb, 0.001f) // original captured gain, not 3f
        assertTrue(state.isEmpty())
    }

    @Test
    fun exceptionReleaseRestoresGain() {
        assertTrue(state.arm("k1"))
        assertEquals(-80f, gainDb, 0.001f)
        try {
            throw RuntimeException("simulated INVITE failure")
        } catch (e: RuntimeException) {
            state.release("k1") // the engine catch releases, then rethrows
        }
        assertEquals(6f, gainDb, 0.001f)
        assertFalse(state.isHeld("k1"))
        assertTrue(state.isEmpty())
    }

    @Test
    fun reArmSameKeyKeepsFirstStartAndSingleCapture() {
        nowMs = 1000
        assertTrue(state.arm("k1"))
        nowMs = 1500
        assertFalse(state.arm("k1")) // idempotent re-arm
        assertEquals(1000L, state.startedMs("k1"))
        nowMs = 1900
        assertEquals(900L, state.release("k1")) // measured from FIRST arm
        assertEquals(6f, gainDb, 0.001f)
    }

    @Test
    fun releaseUnknownKeyIsNoOp() {
        assertNull(state.release("never-armed"))
        assertTrue(gainSets.isEmpty())
        assertEquals(6f, gainDb, 0.001f)
    }

    @Test
    fun secondArmDoesNotRecaptureAfterFirstReleaseCycle() {
        state.arm("k1")
        state.release("k1")
        assertEquals(6f, gainDb, 0.001f)
        gainDb = 2f // user changed gain between calls
        state.arm("k2")
        state.release("k2")
        assertEquals(2f, gainDb, 0.001f) // recaptured fresh on the new cycle
    }
}
