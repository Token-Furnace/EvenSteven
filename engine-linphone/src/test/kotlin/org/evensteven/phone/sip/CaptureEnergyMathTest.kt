package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/** #831 D5: integer energy maths of the capture probe (no Android types). */
class CaptureEnergyMathTest {

    @Test
    fun emptyOrAllZero_readsAsTheFloor() {
        assertEquals(CaptureEnergyMath.FLOOR_DBFS, CaptureEnergyMath.peakDbfs(ShortArray(0), 0))
        assertEquals(
            CaptureEnergyMath.FLOOR_DBFS,
            CaptureEnergyMath.peakDbfs(shortArrayOf(0, 0, 0, 0), 4)
        )
        assertEquals(100, CaptureEnergyMath.zeroPercent(ShortArray(0), 0))
    }

    @Test
    fun peak_isRoundedDbfsOfTheLargestMagnitude() {
        // Half scale is -6 dBFS.
        assertEquals(-6, CaptureEnergyMath.peakDbfs(shortArrayOf(0, 16_384, -100), 3))
        // Full scale is 0 dBFS.
        assertEquals(0, CaptureEnergyMath.peakDbfs(shortArrayOf(-32_768), 1))
        // Negative extremes count by magnitude.
        assertEquals(-6, CaptureEnergyMath.peakDbfs(shortArrayOf(-16_384), 1))
    }

    @Test
    fun count_clampsToTheReadPortion() {
        val samples = shortArrayOf(0, 0, 16_384, 16_384)
        assertEquals(CaptureEnergyMath.FLOOR_DBFS, CaptureEnergyMath.peakDbfs(samples, 2))
        assertEquals(-6, CaptureEnergyMath.peakDbfs(samples, 4))
        assertEquals(-6, CaptureEnergyMath.peakDbfs(samples, 99))
        assertEquals(CaptureEnergyMath.FLOOR_DBFS, CaptureEnergyMath.peakDbfs(samples, -1))
    }

    @Test
    fun zeroPercent_countsOnlyTheReadPortion() {
        assertEquals(50, CaptureEnergyMath.zeroPercent(shortArrayOf(0, 5, 0, -5), 4))
        assertEquals(50, CaptureEnergyMath.zeroPercent(shortArrayOf(0, 5, 0, -5), 2))
        assertEquals(100, CaptureEnergyMath.zeroPercent(shortArrayOf(0, 5), 0))
    }
}
