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

    @Test
    fun mlkitBundledMakesMlKitAvailableOutsideEngineFree() {
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MLKIT_BASIC, engineFree = false, mlkitBundled = true
            )
        )
        // engineFree still wins: no Google deps in that build, ever.
        assertEquals(
            CaptionsEngineVerdict.Unavailable("not available in this build"),
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MLKIT_BASIC, engineFree = true, mlkitBundled = true
            )
        )
    }

    @Test
    fun resolveAutoPrefersAdvancedWhenMlKitIsBundled() {
        assertEquals(
            CaptionsEngine.MLKIT_ADVANCED,
            CaptionsEngineAvailability.resolveAuto(engineFree = false, mlkitBundled = true)
        )
    }

    @Test
    fun nemotronVerdictMirrorsMoonshineProvisioning() {
        // Not bundled: unavailable with the honest reason.
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.NEMOTRON, engineFree = false),
        )
        // Bundled but no model on the phone yet: needs provisioning, never AUTO.
        val noModel = CaptionsEngineFacts(nemotronBundled = true, nemotronModelPresent = false)
        assertEquals(
            CaptionsEngineVerdict.NeedsProvisioning,
            CaptionsEngineAvailability.verdict(CaptionsEngine.NEMOTRON, noModel),
        )
        assertEquals(CaptionsEngine.AUTO, CaptionsEngineAvailability.resolveAuto(noModel))
        // Bundled with its model: available.
        val ready = CaptionsEngineFacts(nemotronBundled = true, nemotronModelPresent = true)
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.NEMOTRON, ready),
        )
    }

    @Test
    fun resolveAutoPrefersNemotronOverMoonshineWhenBothReady() {
        val both = CaptionsEngineFacts(
            moonshineBundled = true,
            moonshineModelPresent = true,
            nemotronBundled = true,
            nemotronModelPresent = true,
        )
        assertEquals(CaptionsEngine.NEMOTRON, CaptionsEngineAvailability.resolveAuto(both))
        // Legacy build-flag view agrees when only the bundles are known.
        assertEquals(
            CaptionsEngine.NEMOTRON,
            CaptionsEngineAvailability.resolveAuto(
                engineFree = false,
                moonshineBundled = true,
                nemotronBundled = true,
            ),
        )
        // ML Kit still outranks both downloadable engines in this order.
        assertEquals(
            CaptionsEngine.MLKIT_ADVANCED,
            CaptionsEngineAvailability.resolveAuto(
                both.copy(
                    mlkitBundled = true,
                    mlkitAdvancedStatus = CaptionsEngineStatus.AVAILABLE,
                ),
            ),
        )
    }
}
