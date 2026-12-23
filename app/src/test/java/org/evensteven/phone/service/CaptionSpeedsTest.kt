package org.evensteven.phone.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionSpeedRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionSpeedsTest {
    private val stored = HashMap<String, CaptionSpeedRecord>()
    private var key: String? = "engine 1"
    private val inCall = MutableStateFlow(false)
    private val captionsOn = MutableStateFlow(true)
    private val modelReady = MutableStateFlow(false)
    private val waits = mutableListOf<Long>()
    private var runs = 0
    private var keyLoads = 0
    private var result: (cancelled: () -> Boolean) -> CaptionSpeed = { CaptionSpeed.FAST }
    private var checkOneSideTooSlow = false
    private val work = ArrayDeque<() -> Unit>()

    private val speeds = CaptionSpeeds(
        check = object : CaptionSpeedCheck {
            override val cacheKey: String?
                get() {
                    keyLoads++
                    return key
                }

            override val oneSideTooSlow: Boolean get() = checkOneSideTooSlow

            override fun run(cancelled: () -> Boolean): CaptionSpeed {
                runs++
                return result(cancelled)
            }
        },
        stored = { stored[it] ?: CaptionSpeedRecord() },
        store = { record, engineKey -> stored[engineKey] = record },
        busy = { inCall.value },
        background = work::addLast,
        pause = { waits += it },
    )

    private fun runWork() = generateSequence { work.removeFirstOrNull() }.forEach { it() }

    /** Runs the automatic check like the app does; [then] changes something and settles. */
    private fun automatic(then: suspend (settle: suspend () -> Unit) -> Unit = {}) = runBlocking {
        val settle: suspend () -> Unit = { repeat(100) { yield() } }
        val job: Job = launch { speeds.checkByItself(captionsOn, modelReady, inCall) }
        settle()
        then(settle)
        job.cancelAndJoin()
    }

    @Test
    fun appStartWithCaptionsOnChecksOnceAndNotAtOnce() {
        automatic()
        assertEquals(1, runs)
        assertEquals(listOf(CaptionSpeeds.APP_START_WAIT_MS), waits)
        assertEquals(CaptionSpeed.FAST, speeds.speed())
        assertFalse(speeds.checking.value)
        automatic()
        assertEquals("a known speed is not measured again", 1, runs)
    }

    @Test
    fun captionsOffChecksNothingUntilTheyAreSwitchedOn() {
        captionsOn.value = false
        automatic { settle ->
            assertEquals(0, runs)
            captionsOn.value = true
            settle()
            assertEquals(1, runs)
            assertEquals(listOf(CaptionSpeeds.FIRST_WAIT_MS), waits)
        }
    }

    @Test
    fun aModelThatArrivesLaterIsCheckedAndTheTriesAreBounded() {
        result = { if (modelReady.value) CaptionSpeed.SLOW else CaptionSpeed.UNKNOWN }
        automatic { settle ->
            assertEquals(1 + CaptionSpeeds.RETRY_WAITS_MS.size, runs)
            modelReady.value = true
            settle()
            assertEquals(CaptionSpeed.SLOW, speeds.speed())
        }
    }

    @Test
    fun noAutomaticCheckDuringACallButAfterIt() {
        inCall.value = true
        automatic { settle ->
            assertEquals(0, runs)
            assertTrue(waits.isEmpty())
            inCall.value = false
            settle()
            assertEquals(1, runs)
        }
    }

    @Test
    fun anEngineThatFailsDoesNotEndTheAutomaticCheck() {
        result = { if (runs < 3) error("native") else CaptionSpeed.FAST }
        automatic()
        assertEquals(CaptionSpeed.FAST, speeds.speed())
    }

    @Test
    fun aCallStopsTheCheckAndKeepsTheOldResult() {
        stored["engine 1"] = CaptionSpeedRecord(CaptionSpeed.SLOW)
        result = { cancelled ->
            inCall.value = true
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
        automatic()
        speeds.fellBehind()
        assertEquals(CaptionSpeed.UNKNOWN, speeds.speed())
        automatic()
        assertEquals(2, runs)
        assertEquals(CaptionSpeed.FAST, speeds.speed())
    }

    private fun slowCallThenCheck() {
        speeds.fellBehind()
        automatic()
    }

    @Test
    fun aPhoneThatPassesTheCheckButNotItsCallsEndsAsSlow() {
        automatic()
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
        automatic()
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

    @Test
    fun theCallerNeverLoadsTheEngine() {
        stored["engine 1"] = CaptionSpeedRecord(CaptionSpeed.FAST)
        assertEquals("not ready is unknown", CaptionSpeed.UNKNOWN, speeds.speed())
        speeds.fellBehind()
        speeds.keptUp()
        assertEquals(0, keyLoads)
        assertEquals(CaptionSpeedRecord(CaptionSpeed.FAST), stored["engine 1"])
        work.removeFirst()()
        assertEquals("recorded once the engine is loaded", CaptionSpeedRecord(CaptionSpeed.UNKNOWN, 1), stored["engine 1"])
        runWork()
        assertEquals(1, keyLoads)
    }

    @Test
    fun theStoredSpeedIsReadyInTheCallThatStartedTheApp() {
        stored["engine 1"] = CaptionSpeedRecord(CaptionSpeed.SLOW)
        inCall.value = true
        automatic()
        assertEquals(CaptionSpeed.SLOW, speeds.speed())
        assertEquals(0, runs)
    }

    @Test
    fun aOneSideTooSlowVerdictIsStoredWithTheSlowResult() {
        result = { CaptionSpeed.SLOW }
        checkOneSideTooSlow = true
        speeds.checkAgain()
        runWork()
        assertEquals(
            CaptionSpeedRecord(CaptionSpeed.SLOW, 0, oneSideTooSlow = true),
            stored["engine 1"],
        )
        // A later passing user check clears the demotion again.
        result = { CaptionSpeed.FAST }
        checkOneSideTooSlow = false
        speeds.checkAgain()
        runWork()
        assertEquals(CaptionSpeedRecord(CaptionSpeed.FAST), stored["engine 1"])
    }

    @Test
    fun unknownStoresNothingAndCallsBehindKeepTheFlag() {
        result = { CaptionSpeed.UNKNOWN }
        checkOneSideTooSlow = true
        speeds.checkAgain()
        runWork()
        assertEquals(null, stored["engine 1"])
        stored["engine 1"] = CaptionSpeedRecord(CaptionSpeed.SLOW, 0, oneSideTooSlow = true)
        speeds.fellBehind()
        runWork()
        assertEquals(
            CaptionSpeedRecord(CaptionSpeed.SLOW, 0, oneSideTooSlow = true),
            stored["engine 1"],
        )
    }
}
