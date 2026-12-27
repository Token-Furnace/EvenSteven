package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionPlan
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The heat limit of CPU-route captions (#834). Status: 0 none, 2 moderate, 3 severe. */
class CaptionHeatTest {

    private var now = 0L
    private val policy = HeatPolicy { now }

    private fun at(seconds: Int, status: Int, headroom: Float = Float.NaN): CaptionHeat {
        now = seconds * 1000L
        return policy.onReading(status, headroom)
    }

    @Test
    fun stepsUpAtOnceFromStatusOrHeadroom() {
        assertEquals(CaptionHeat.NONE, at(0, 1, 0.89f))
        assertEquals(CaptionHeat.OTHER_ONLY, at(1, 0, 0.9f))
        assertEquals(CaptionHeat.PAUSED, at(2, 0, 1.0f))
        assertEquals(CaptionHeat.OTHER_ONLY, HeatPolicy { 0L }.onReading(2, Float.NaN))
        assertEquals(CaptionHeat.PAUSED, HeatPolicy { 0L }.onReading(3, Float.NaN))
    }

    @Test
    fun stepsDownOnlyAfterTheHoldAndWithClearlyLowerReadings() {
        assertEquals(CaptionHeat.PAUSED, at(0, 3))
        assertEquals("too soon", CaptionHeat.PAUSED, at(19, 0, 0.5f))
        assertEquals("not clearly cooler", CaptionHeat.PAUSED, at(21, 0, 0.96f))
        assertEquals(CaptionHeat.OTHER_ONLY, at(22, 2, 0.94f))
        assertEquals("hysteresis", CaptionHeat.OTHER_ONLY, at(50, 0, 0.86f))
        assertEquals(CaptionHeat.NONE, at(51, 0, 0.84f))
    }

    @Test
    fun aPhoneWithoutHeadroomCoolsByStatus() {
        at(0, 2)
        assertEquals(CaptionHeat.NONE, at(20, 1))
    }

    @Test
    fun thePlanFollowsTheHeatAndTellsWhichSidesItCost() {
        val calls = SlowPhoneCalls { SlowPhoneCaptions.ASK }
        calls.begin("a")
        assertTrue(calls.onHeat(CaptionHeat.OTHER_ONLY))
        assertFalse(calls.onHeat(CaptionHeat.OTHER_ONLY))
        assertEquals(CaptionPlan(far = true, near = NearCaptions.NONE, ask = false), calls.wanted("a"))
        assertEquals(setOf(PcmTapDirection.NEAR), calls.heatOff("a"))
        calls.onHeat(CaptionHeat.PAUSED)
        assertEquals(false, calls.wanted("a")?.far)
        assertEquals(PcmTapDirection.entries.toSet(), calls.heatOff("a"))
        calls.onHeat(CaptionHeat.NONE)
        assertEquals(CaptionPlan(far = true, near = NearCaptions.LIVE, ask = false), calls.wanted("a"))
        assertEquals(emptySet<PcmTapDirection>(), calls.heatOff("a"))
    }

    @Test
    fun aSideAlreadyGivenUpIsNotCountedAsLostToHeat() {
        val calls = SlowPhoneCalls { SlowPhoneCaptions.OTHER_PERSON_ONLY }
        calls.begin("a")
        calls.onFellBehind("a")
        calls.onHeat(CaptionHeat.OTHER_ONLY)
        assertEquals(emptySet<PcmTapDirection>(), calls.heatOff("a"))
    }
}
