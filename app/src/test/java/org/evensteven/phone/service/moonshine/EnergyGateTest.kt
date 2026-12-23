package org.evensteven.phone.service.moonshine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * DESIGN-B 9.1 I at gate level: all-zero input never opens the gate, the
 * thresholds are edges with hysteresis, the hangover keeps the tail of speech,
 * and speech after silence is not clipped.
 */
class EnergyGateTest {

    private val gate = EnergyGate()

    private fun chunk(amplitude: Int, n: Int = 1280): ShortArray =
        ShortArray(n) { amplitude.toShort() }

    @Test
    fun zerosNeverOpen() {
        repeat(125) { // 10 s of silence
            assertFalse("zero chunk $it must stay closed", gate.isOpen(chunk(0)))
        }
    }

    @Test
    fun opensAtThresholdAndHysteresisHolds() {
        // -45 dBFS is ~185 counts RMS: at/above opens, below does not.
        val openDbfs = EnergyGate.rmsDbfs(chunk(185))
        assertTrue("185 counts should be >= -45 dBFS, was $openDbfs", openDbfs >= -45.0)
        assertTrue(gate.isOpen(chunk(185)))
        // -47ish (band): state unchanged while open, no hangover burn.
        repeat(10) { assertTrue(gate.isOpen(chunk(120))) }
        // -50 or below: close only after the hangover.
        assertTrue(EnergyGate.rmsDbfs(chunk(50)) <= -50.0)
    }

    @Test
    fun hangoverKeepsThreeChunksAfterLastOpen() {
        assertTrue(gate.isOpen(chunk(200)))
        repeat(3) { i -> assertTrue("hangover chunk $i", gate.isOpen(chunk(0))) }
        assertFalse("4th silent chunk closes", gate.isOpen(chunk(0)))
    }

    @Test
    fun closedGateStaysClosedInHysteresisBand() {
        assertFalse(gate.isOpen(chunk(0)))
        repeat(5) { assertFalse(gate.isOpen(chunk(120))) }
    }

    @Test
    fun speechAfterSilenceNotClipped() {
        repeat(20) { gate.isOpen(chunk(0)) }
        assertTrue(gate.isOpen(chunk(10_000)))
    }

    @Test
    fun resetClosesGate() {
        assertTrue(gate.isOpen(chunk(10_000)))
        gate.reset()
        assertFalse(gate.isOpen(chunk(0)))
    }

    @Test
    fun dbfsReferenceIsFullScaleSquare() {
        // A full-scale square wave is 0 dBFS; a full-scale sine ~ -3 dBFS.
        assertTrue(abs(EnergyGate.rmsDbfs(chunk(32767))) < 0.001)
        assertTrue(abs(EnergyGate.rmsDbfs(chunk(23170)) - (-3.01)) < 0.05)
    }
}
