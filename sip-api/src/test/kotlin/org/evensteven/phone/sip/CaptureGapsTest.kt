package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureGapsTest {
    private val rate = 16_000
    private fun sound(ms: Int) = ShortArray(rate * ms / 1000) { if (it % 2 == 0) 100 else -100 }
    private fun zero(ms: Int) = ShortArray(rate * ms / 1000)
    private fun join(vararg parts: ShortArray) = parts.fold(ShortArray(0)) { a, b -> a + b }
    private fun analyze(s: ShortArray) = CaptureGaps.analyze(s, s.size, rate)

    @Test fun countsHolesInsideSound() = assertEquals(
        CaptureGaps.Summary(2, 45, 30),
        analyze(join(sound(100), zero(15), sound(50), zero(30), sound(100)))
    )

    @Test fun ignoresLeadingAndTrailingSilence() = assertEquals(
        CaptureGaps.Summary(0, 0, 0),
        analyze(join(zero(500), sound(100), zero(500)))
    )

    @Test fun ignoresZeroCrossingsAndShortRuns() = assertEquals(
        CaptureGaps.Summary(0, 0, 0),
        analyze(join(sound(100), zero(5), sound(100)))
    )

    @Test fun allSilentHasNoHoles() = assertEquals(CaptureGaps.Summary(0, 0, 0), analyze(zero(1000)))
}
