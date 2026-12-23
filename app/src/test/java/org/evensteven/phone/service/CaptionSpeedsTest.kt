package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionSpeedRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionSpeedsTest {
    private val stored = HashMap<String, CaptionSpeedRecord>()
    private var key: String? = "engine 1"
    private var inCall = false
    private var runs = 0
    private var result: (cancelled: () -> Boolean) -> CaptionSpeed = { CaptionSpeed.FAST }
    private val work = ArrayDeque<() -> Unit>()

    private val speeds = CaptionSpeeds(
        check = object : CaptionSpeedCheck {
            override val cacheKey get() = key
            override fun run(cancelled: () -> Boolean): CaptionSpeed {
                runs++
                return result(cancelled)
            }
        },
        stored = { stored[it] ?: CaptionSpeedRecord() },
        store = { record, engineKey -> stored[engineKey] = record },
        inCall = { inCall },
        background = work::addLast,
    )

    private fun runWork() = generateSequence { work.removeFirstOrNull() }.forEach { it() }

    @Test
    fun switchingCaptionsOnChecksOnlyOnce() {
        speeds.checkIfUnknown()
        assertTrue(speeds.checking.value)
        speeds.checkAgain()
        runWork()
        assertFalse(speeds.checking.value)
        speeds.checkIfUnknown()
        runWork()
        assertEquals(1, runs)
        assertEquals(CaptionSpeed.FAST, speeds.speed())
        speeds.checkAgain()
        runWork()
        assertEquals(2, runs)
    }

    @Test
    fun aCallStopsTheCheckAndKeepsTheOldResult() {
        stored["engine 1"] = CaptionSpeedRecord(CaptionSpeed.SLOW)
        result = { cancelled ->
            inCall = true
            if (cancelled()) CaptionSpeed.UNKNOWN else CaptionSpeed.FAST
        }
        speeds.checkAgain()
        runWork()
        assertEquals(CaptionSpeed.SLOW, speeds.speed())
        speeds.checkAgain()
        runWork()
        assertEquals("no check during a call", 1, runs)
    }

    @Test
    fun oneSlowCallOnlyAsksForANewCheck() {
        speeds.checkIfUnknown()
        runWork()
        speeds.fellBehind()
        assertEquals(CaptionSpeed.UNKNOWN, speeds.speed())
        speeds.checkIfUnknown()
        runWork()
        assertEquals(2, runs)
        assertEquals(CaptionSpeed.FAST, speeds.speed())
    }

    private fun slowCallThenCheck() {
        speeds.fellBehind()
        speeds.checkIfUnknown()
        runWork()
    }

    @Test
    fun aPhoneThatPassesTheCheckButNotItsCallsEndsAsSlow() {
        repeat(CaptionSpeeds.CALLS_BEHIND_FOR_SLOW - 1) { slowCallThenCheck() }
        assertEquals(CaptionSpeed.FAST, speeds.speed())
        slowCallThenCheck()
        assertEquals(CaptionSpeed.SLOW, speeds.speed())
        speeds.fellBehind()
        assertEquals("never weaker than SLOW", CaptionSpeed.SLOW, speeds.speed())

        speeds.checkAgain()
        runWork()
        assertEquals(CaptionSpeed.FAST, speeds.speed())
        slowCallThenCheck()
        assertEquals("Check again forgets the slow calls", CaptionSpeed.FAST, speeds.speed())
    }

    @Test
    fun aGoodCallForgetsTheSlowOnes() {
        repeat(CaptionSpeeds.CALLS_BEHIND_FOR_SLOW * 2) {
            slowCallThenCheck()
            speeds.keptUp()
        }
        assertEquals(CaptionSpeed.FAST, speeds.speed())
    }

    @Test
    fun aFailingCheckDoesNotBlockTheNextOne() {
        result = { error("native") }
        speeds.checkAgain()
        runCatching { runWork() }
        assertFalse(speeds.checking.value)
    }

    @Test
    fun withoutAnEngineNothingIsStored() {
        key = null
        speeds.fellBehind()
        speeds.checkAgain()
        runWork()
        assertTrue(stored.isEmpty())
        assertEquals(CaptionSpeed.UNKNOWN, speeds.speed())
    }
}
