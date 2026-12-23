package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionsEngineAvailabilitySeatMatrixTest {

    // -- helpers ----------------------------------------------------------

    private fun matrixFacts(
        advanced: CaptionsEngineStatus,
        basic: CaptionsEngineStatus,
        moonshineModelPresent: Boolean,
    ) = CaptionsEngineFacts(
        engineFree = false,
        mlkitBundled = true,
        moonshineBundled = true,
        moonshineModelPresent = moonshineModelPresent,
        mlkitAdvancedStatus = advanced,
        mlkitBasicStatus = basic,
    )

    private data class MatrixCase(
        val advanced: CaptionsEngineStatus,
        val basic: CaptionsEngineStatus,
        val moonshineModelPresent: Boolean,
        val expected: CaptionsEngine,
    )

    // -- full AUTO matrix: 5 Advanced x 3 Basic x 2 Moonshine = 30 rows ---
    // engineFree=false, mlkitBundled=true, moonshineBundled=true throughout.
    // Order: MLKIT_ADVANCED -> MLKIT_BASIC -> MOONSHINE -> AUTO (fallback).

    @Test
    fun resolveAutoFullMatrix() {
        val cases = listOf(
            // Advanced AVAILABLE -> always ADVANCED.
            MatrixCase(CaptionsEngineStatus.AVAILABLE, CaptionsEngineStatus.AVAILABLE, true, CaptionsEngine.MLKIT_ADVANCED),
            MatrixCase(CaptionsEngineStatus.AVAILABLE, CaptionsEngineStatus.AVAILABLE, false, CaptionsEngine.MLKIT_ADVANCED),
            MatrixCase(CaptionsEngineStatus.AVAILABLE, CaptionsEngineStatus.DOWNLOADABLE, true, CaptionsEngine.MLKIT_ADVANCED),
            MatrixCase(CaptionsEngineStatus.AVAILABLE, CaptionsEngineStatus.DOWNLOADABLE, false, CaptionsEngine.MLKIT_ADVANCED),
            MatrixCase(CaptionsEngineStatus.AVAILABLE, CaptionsEngineStatus.UNAVAILABLE, true, CaptionsEngine.MLKIT_ADVANCED),
            MatrixCase(CaptionsEngineStatus.AVAILABLE, CaptionsEngineStatus.UNAVAILABLE, false, CaptionsEngine.MLKIT_ADVANCED),
            // Advanced DOWNLOADABLE (NeedsProvisioning, never selected).
            MatrixCase(CaptionsEngineStatus.DOWNLOADABLE, CaptionsEngineStatus.AVAILABLE, true, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.DOWNLOADABLE, CaptionsEngineStatus.AVAILABLE, false, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.DOWNLOADABLE, CaptionsEngineStatus.DOWNLOADABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.DOWNLOADABLE, CaptionsEngineStatus.DOWNLOADABLE, false, CaptionsEngine.AUTO),
            MatrixCase(CaptionsEngineStatus.DOWNLOADABLE, CaptionsEngineStatus.UNAVAILABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.DOWNLOADABLE, CaptionsEngineStatus.UNAVAILABLE, false, CaptionsEngine.AUTO),
            // Advanced DOWNLOADING (never selected).
            MatrixCase(CaptionsEngineStatus.DOWNLOADING, CaptionsEngineStatus.AVAILABLE, true, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.DOWNLOADING, CaptionsEngineStatus.AVAILABLE, false, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.DOWNLOADING, CaptionsEngineStatus.DOWNLOADABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.DOWNLOADING, CaptionsEngineStatus.DOWNLOADABLE, false, CaptionsEngine.AUTO),
            MatrixCase(CaptionsEngineStatus.DOWNLOADING, CaptionsEngineStatus.UNAVAILABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.DOWNLOADING, CaptionsEngineStatus.UNAVAILABLE, false, CaptionsEngine.AUTO),
            // Advanced UNAVAILABLE (e.g. no AICore on the S20).
            MatrixCase(CaptionsEngineStatus.UNAVAILABLE, CaptionsEngineStatus.AVAILABLE, true, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.UNAVAILABLE, CaptionsEngineStatus.AVAILABLE, false, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.UNAVAILABLE, CaptionsEngineStatus.DOWNLOADABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.UNAVAILABLE, CaptionsEngineStatus.DOWNLOADABLE, false, CaptionsEngine.AUTO),
            MatrixCase(CaptionsEngineStatus.UNAVAILABLE, CaptionsEngineStatus.UNAVAILABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.UNAVAILABLE, CaptionsEngineStatus.UNAVAILABLE, false, CaptionsEngine.AUTO),
            // Advanced UNKNOWN (never selected).
            MatrixCase(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.AVAILABLE, true, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.AVAILABLE, false, CaptionsEngine.MLKIT_BASIC),
            MatrixCase(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.DOWNLOADABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.DOWNLOADABLE, false, CaptionsEngine.AUTO),
            MatrixCase(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.UNAVAILABLE, true, CaptionsEngine.MOONSHINE),
            MatrixCase(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.UNAVAILABLE, false, CaptionsEngine.AUTO),
        )
        assertEquals(30, cases.size)
        for (case in cases) {
            assertEquals(
                "advanced=${case.advanced} basic=${case.basic} " +
                    "moonshineModelPresent=${case.moonshineModelPresent}",
                case.expected,
                CaptionsEngineAvailability.resolveAuto(
                    matrixFacts(case.advanced, case.basic, case.moonshineModelPresent)
                ),
            )
        }
    }

    @Test
    fun resolveAutoSelectsMoonshineInS20Case() {
        // No AICore: Advanced UNAVAILABLE, Basic only DOWNLOADABLE,
        // Moonshine model present -> MOONSHINE (not Advanced, defect #834).
        assertEquals(
            CaptionsEngine.MOONSHINE,
            CaptionsEngineAvailability.resolveAuto(
                matrixFacts(
                    CaptionsEngineStatus.UNAVAILABLE,
                    CaptionsEngineStatus.DOWNLOADABLE,
                    moonshineModelPresent = true,
                )
            ),
        )
    }

    @Test
    fun resolveAutoSelectsAdvancedWhenAdvancedAvailable() {
        assertEquals(
            CaptionsEngine.MLKIT_ADVANCED,
            CaptionsEngineAvailability.resolveAuto(
                matrixFacts(
                    CaptionsEngineStatus.AVAILABLE,
                    CaptionsEngineStatus.AVAILABLE,
                    moonshineModelPresent = true,
                )
            ),
        )
    }

    @Test
    fun resolveAutoSelectsBasicWhenAdvancedUnavailableAndBasicAvailable() {
        // Order ADVANCED -> BASIC -> MOONSHINE: Basic beats a present
        // Moonshine. (Any old test expecting MOONSHINE before BASIC assumed
        // the old ADVANCED -> MOONSHINE -> BASIC order and is changed to
        // expect BASIC here.)
        assertEquals(
            CaptionsEngine.MLKIT_BASIC,
            CaptionsEngineAvailability.resolveAuto(
                matrixFacts(
                    CaptionsEngineStatus.UNAVAILABLE,
                    CaptionsEngineStatus.AVAILABLE,
                    moonshineModelPresent = true,
                )
            ),
        )
    }

    @Test
    fun resolveAutoReturnsAutoWhenNoEngineAvailable() {
        assertEquals(
            CaptionsEngine.AUTO,
            CaptionsEngineAvailability.resolveAuto(
                matrixFacts(
                    CaptionsEngineStatus.UNAVAILABLE,
                    CaptionsEngineStatus.DOWNLOADABLE,
                    moonshineModelPresent = false,
                )
            ),
        )
    }

    @Test
    fun resolveAutoNeverSelectsNeedsProvisioningUnknownOrDownloading() {
        // Beyond the required matrix: Basic UNKNOWN / DOWNLOADING also
        // never selected; with no Moonshine model the result is AUTO.
        for (basic in listOf(CaptionsEngineStatus.UNKNOWN, CaptionsEngineStatus.DOWNLOADING)) {
            assertEquals(
                CaptionsEngine.AUTO,
                CaptionsEngineAvailability.resolveAuto(
                    matrixFacts(CaptionsEngineStatus.UNKNOWN, basic, moonshineModelPresent = false)
                ),
            )
            assertEquals(
                CaptionsEngine.MOONSHINE,
                CaptionsEngineAvailability.resolveAuto(
                    matrixFacts(CaptionsEngineStatus.UNKNOWN, basic, moonshineModelPresent = true)
                ),
            )
        }
    }

    // -- engineFree ---------------------------------------------------------

    @Test
    fun engineFreeNeverResolvesToMlKitEvenWhenBundledAndAvailable() {
        val facts = CaptionsEngineFacts(
            engineFree = true,
            mlkitBundled = true,
            moonshineBundled = true,
            moonshineModelPresent = true,
            mlkitAdvancedStatus = CaptionsEngineStatus.AVAILABLE,
            mlkitBasicStatus = CaptionsEngineStatus.AVAILABLE,
        )
        assertEquals(CaptionsEngine.MOONSHINE, CaptionsEngineAvailability.resolveAuto(facts))
        assertEquals(
            CaptionsEngine.AUTO,
            CaptionsEngineAvailability.resolveAuto(facts.copy(moonshineModelPresent = false)),
        )
    }

    @Test
    fun engineFreeWinsOverBundledAndAvailableInVerdict() {
        val facts = CaptionsEngineFacts(
            engineFree = true,
            mlkitBundled = true,
            mlkitAdvancedStatus = CaptionsEngineStatus.AVAILABLE,
            mlkitBasicStatus = CaptionsEngineStatus.AVAILABLE,
        )
        val expected = CaptionsEngineVerdict.Unavailable("not available in this build")
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts))
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts))
    }

    // -- ML Kit verdicts by status -------------------------------------------

    @Test
    fun mlkitDownloadableIsNeedsProvisioningNeverAvailable() {
        val facts = matrixFacts(
            CaptionsEngineStatus.DOWNLOADABLE,
            CaptionsEngineStatus.DOWNLOADABLE,
            moonshineModelPresent = true,
        )
        assertEquals(
            CaptionsEngineVerdict.NeedsProvisioning,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts),
        )
        assertEquals(
            CaptionsEngineVerdict.NeedsProvisioning,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts),
        )
    }

    @Test
    fun mlkitAvailableIsAvailable() {
        val facts = matrixFacts(
            CaptionsEngineStatus.AVAILABLE,
            CaptionsEngineStatus.AVAILABLE,
            moonshineModelPresent = false,
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts),
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts),
        )
    }

    @Test
    fun mlkitDownloadingIsUnavailableDownloading() {
        val facts = matrixFacts(
            CaptionsEngineStatus.DOWNLOADING,
            CaptionsEngineStatus.DOWNLOADING,
            moonshineModelPresent = true,
        )
        val expected = CaptionsEngineVerdict.Unavailable("model download in progress")
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts))
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts))
    }

    @Test
    fun mlkitUnavailableIsUnavailableMissingSpeechServicesOrAICore() {
        val facts = matrixFacts(
            CaptionsEngineStatus.UNAVAILABLE,
            CaptionsEngineStatus.UNAVAILABLE,
            moonshineModelPresent = true,
        )
        val expected = CaptionsEngineVerdict.Unavailable(
            "Speech Services by Google / AICore missing or device unsupported"
        )
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts))
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts))
    }

    @Test
    fun mlkitUnknownIsUnavailableAvailabilityUnknown() {
        val facts = matrixFacts(
            CaptionsEngineStatus.UNKNOWN,
            CaptionsEngineStatus.UNKNOWN,
            moonshineModelPresent = true,
        )
        val expected = CaptionsEngineVerdict.Unavailable("availability unknown")
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts))
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts))
    }

    @Test
    fun mlkitNotBundledIsUnavailableEvenWhenStatusAvailable() {
        val facts = matrixFacts(
            CaptionsEngineStatus.AVAILABLE,
            CaptionsEngineStatus.AVAILABLE,
            moonshineModelPresent = true,
        ).copy(mlkitBundled = false)
        val expected = CaptionsEngineVerdict.Unavailable("engine not bundled in this build")
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts))
        assertEquals(expected, CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts))
    }

    // -- Moonshine verdicts ----------------------------------------------------

    @Test
    fun moonshineBundledButModelAbsentIsUnavailable() {
        val facts = matrixFacts(
            CaptionsEngineStatus.AVAILABLE,
            CaptionsEngineStatus.AVAILABLE,
            moonshineModelPresent = false,
        )
        assertEquals(
            CaptionsEngineVerdict.Unavailable("model files not bundled or provisioned"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, facts),
        )
    }

    @Test
    fun moonshineNotBundledIsUnavailableEvenWhenModelPresent() {
        val facts = matrixFacts(
            CaptionsEngineStatus.AVAILABLE,
            CaptionsEngineStatus.AVAILABLE,
            moonshineModelPresent = true,
        ).copy(moonshineBundled = false)
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, facts),
        )
    }

    @Test
    fun moonshineBundledAndModelPresentIsAvailable() {
        val facts = matrixFacts(
            CaptionsEngineStatus.UNAVAILABLE,
            CaptionsEngineStatus.UNAVAILABLE,
            moonshineModelPresent = true,
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, facts),
        )
    }

    // -- manual verdicts: honest per engine, no substitution in verdict() -----

    @Test
    fun autoVerdictIsAlwaysAvailable() {
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.AUTO, CaptionsEngineFacts()),
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.AUTO,
                CaptionsEngineFacts(engineFree = true),
            ),
        )
    }

    @Test
    fun manualVerdictsReportEachEngineHonestlyWithoutSubstitution() {
        // Advanced UNAVAILABLE stays Unavailable even though Basic and
        // Moonshine are available; verdict() must not substitute.
        val facts = matrixFacts(
            CaptionsEngineStatus.UNAVAILABLE,
            CaptionsEngineStatus.AVAILABLE,
            moonshineModelPresent = true,
        )
        assertTrue(
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, facts)
                is CaptionsEngineVerdict.Unavailable
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_BASIC, facts),
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, facts),
        )

        // Moonshine absent stays Unavailable even though ML Kit is available.
        val moonshineAbsent = facts.copy(moonshineModelPresent = false)
        assertTrue(
            CaptionsEngineAvailability.verdict(CaptionsEngine.MOONSHINE, moonshineAbsent)
                is CaptionsEngineVerdict.Unavailable
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(CaptionsEngine.MLKIT_ADVANCED, moonshineAbsent.copy(
                mlkitAdvancedStatus = CaptionsEngineStatus.AVAILABLE,
            )),
        )
    }

    // -- backward-compatible overloads -----------------------------------------
    // Old tests/signatures: verdict(engine, engineFree, moonshineBundled,
    // mlkitBundled) and resolveAuto(engineFree, moonshineBundled,
    // mlkitBundled), mapping to AVAILABLE iff mlkitBundled && !engineFree and
    // moonshineModelPresent = moonshineBundled.

    @Test
    fun resolveAutoPrefersAdvancedWhenMlKitIsBundled() {
        // Kept from the old test suite; expectation unchanged (ADVANCED).
        assertEquals(
            CaptionsEngine.MLKIT_ADVANCED,
            CaptionsEngineAvailability.resolveAuto(
                engineFree = false,
                moonshineBundled = true,
                mlkitBundled = true,
            ),
        )
    }

    @Test
    fun legacyVerdictMlKitBundledAndNotEngineFreeIsAvailable() {
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MLKIT_BASIC,
                engineFree = false,
                moonshineBundled = false,
                mlkitBundled = true,
            ),
        )
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MLKIT_ADVANCED,
                engineFree = false,
                mlkitBundled = true,
            ),
        )
    }

    @Test
    fun legacyVerdictMlKitNotBundledIsUnavailable() {
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MLKIT_BASIC,
                engineFree = false,
                moonshineBundled = true,
                mlkitBundled = false,
            ),
        )
    }

    @Test
    fun legacyVerdictEngineFreeIsUnavailableEvenWhenBundled() {
        assertEquals(
            CaptionsEngineVerdict.Unavailable("not available in this build"),
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MLKIT_ADVANCED,
                engineFree = true,
                moonshineBundled = false,
                mlkitBundled = true,
            ),
        )
    }

    @Test
    fun legacyVerdictMoonshineBundledIsAvailableNotBundledIsUnavailable() {
        assertEquals(
            CaptionsEngineVerdict.Available,
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MOONSHINE,
                engineFree = false,
                moonshineBundled = true,
                mlkitBundled = false,
            ),
        )
        assertEquals(
            CaptionsEngineVerdict.Unavailable("engine not bundled in this build"),
            CaptionsEngineAvailability.verdict(
                CaptionsEngine.MOONSHINE,
                engineFree = false,
                moonshineBundled = false,
                mlkitBundled = true,
            ),
        )
    }

    @Test
    fun legacyResolveAutoFallsBackToMoonshineWhenEngineFree() {
        assertEquals(
            CaptionsEngine.MOONSHINE,
            CaptionsEngineAvailability.resolveAuto(
                engineFree = true,
                moonshineBundled = true,
                mlkitBundled = true,
            ),
        )
    }

    @Test
    fun legacyResolveAutoNeverPicksMlKitWhenEngineFree() {
        assertEquals(
            CaptionsEngine.AUTO,
            CaptionsEngineAvailability.resolveAuto(
                engineFree = true,
                moonshineBundled = false,
                mlkitBundled = true,
            ),
        )
    }

    @Test
    fun legacyResolveAutoReturnsAutoWhenNothingBundled() {
        assertEquals(
            CaptionsEngine.AUTO,
            CaptionsEngineAvailability.resolveAuto(
                engineFree = false,
                moonshineBundled = false,
                mlkitBundled = false,
            ),
        )
    }
}
