package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionsEngineAvailabilityTest {

    @Test
    fun autoIsAlwaysAvailableInBothBuildFlavours() {
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.AUTO, engineFree = false)
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.AUTO, engineFree = true)
        )
    }

    @Test
    fun concreteEnginesAreUnavailableInThisSlice() {
        for (engineFree in listOf(false, true)) {
            for (engine in
                listOf(
                    CaptionsEngine.MOONSHINE,
                    CaptionsEngine.MLKIT_BASIC,
                    CaptionsEngine.MLKIT_ADVANCED
                )) {
                val verdict = CaptionsEngineAvailability.verdict(engine, engineFree)
                assertTrue(verdict is CaptionsEngineVerdict.Unavailable)
            }
        }
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, engineFree = false)
        )
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, engineFree = false)
        )
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, engineFree = false)
        )
    }

    @Test
    fun engineFreeNeverOffersMlKit() {
        assertEquals(
            CaptionsEngineVerdict.Unavailable("not available in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, engineFree = true)
        )
        assertEquals(
            CaptionsEngineVerdict.Unavailable("not available in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, engineFree = true)
        )
    }

    @Test
    fun resolveAutoNeverReturnsMlKitInEngineFree() {
        val resolved = CaptionsEngineAvailability.resolveAuto(engineFree = true)
        assertTrue(resolved != CaptionsEngine.MLKIT_BASIC)
        assertTrue(resolved != CaptionsEngine.MLKIT_ADVANCED)
    }

    @Test
    fun resolveAutoFallsBackToAutoWhenNothingIsBundled() {
        assertEquals(CaptionsEngine.AUTO, CaptionsEngineAvailability.resolveAuto(engineFree = false))
        assertEquals(CaptionsEngine.AUTO, CaptionsEngineAvailability.resolveAuto(engineFree = true))
    }
}
