package org.evensteven.phone.service.npu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gates and fingerprint+versionCode caching of [DeviceNpuCaptionsCheck]
 * (#834). The binder probe is injected, so no Android/Binder types run.
 */
class NpuCaptionsCheckTest {

    private class Harness(
        var abis: Collection<String> = listOf("arm64-v8a", "armeabi-v7a"),
        var soc: String? = "SM8750",
        var fingerprint: String = "fp-one",
        var versionCode: Int = 12,
        var filesPresent: Boolean = true,
        var probeOutcome: DeviceNpuCaptionsCheck.BackendProbeOutcome =
            DeviceNpuCaptionsCheck.BackendProbeOutcome.OPENED,
        var probeThrows: Boolean = false,
    ) {
        var probeCalls = 0
        var appStart = "start-1"
        val cache = MemoryNpuSupportCache()

        fun check(): DeviceNpuCaptionsCheck = DeviceNpuCaptionsCheck(
            supportedAbis = { abis },
            socModel = { soc },
            fingerprint = { fingerprint },
            versionCode = { versionCode },
            modelPresent = { filesPresent },
            backendProbe = {
                probeCalls++
                if (probeThrows) throw IllegalStateException("scripted probe failure")
                probeOutcome
            },
            cache = cache,
            appStart = { appStart },
        )
    }

    private fun unsupported(reason: NpuCaptionsCheck.Reason) =
        NpuCaptionsCheck.Result.Unsupported(reason)

    private fun unconfirmed(reason: NpuCaptionsCheck.Reason) =
        NpuCaptionsCheck.Result.Unsupported(reason, confirmed = false)

    @Test
    fun arm64WithChipAndFilesAndOpenedBackendIsSupported() {
        val h = Harness()
        assertEquals(NpuCaptionsCheck.Result.Supported, h.check().result())
        assertEquals(1, h.probeCalls)
    }

    @Test
    fun nonArm64IsUnsupportedAndNeverProbes() {
        val h = Harness(abis = listOf("x86_64"))
        assertEquals(unsupported(NpuCaptionsCheck.Reason.NOT_ARM64), h.check().result())
        assertEquals(0, h.probeCalls)
    }

    @Test
    fun chipOutsideTheCompiledModelTableIsUnsupportedAndNeverProbes() {
        for (soc in listOf("SM9999", null, "", "  ")) {
            val h = Harness(soc = soc)
            assertEquals(
                unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP),
                h.check().result(),
            )
            assertEquals(0, h.probeCalls)
        }
    }

    @Test
    fun socModelSelectsTheRowCaseInsensitivelyButIsNotProofAlone() {
        // Row selected, files missing: still unsupported, still no probe.
        val missing = Harness(soc = " sm8750 ", filesPresent = false)
        assertEquals(
            unsupported(NpuCaptionsCheck.Reason.MODEL_FILES_MISSING),
            missing.check().result(),
        )
        assertEquals(0, missing.probeCalls)
        // Row selected and files present: the probe decides.
        val present = Harness(soc = "sm8750")
        assertEquals(NpuCaptionsCheck.Result.Supported, present.check().result())
        assertEquals(1, present.probeCalls)
    }

    @Test
    fun driverDeathWhileProbingCountsAsUnsupported() {
        val h = Harness(probeOutcome = DeviceNpuCaptionsCheck.BackendProbeOutcome.DRIVER_DIED)
        assertEquals(
            unconfirmed(NpuCaptionsCheck.Reason.DRIVER_UNAVAILABLE),
            h.check().result(),
        )
    }

    @Test
    fun probeOutcomesMapToCategoryReasons() {
        fun reasonFor(outcome: DeviceNpuCaptionsCheck.BackendProbeOutcome) =
            (Harness(probeOutcome = outcome).check().result() as NpuCaptionsCheck.Result.Unsupported).reason

        assertEquals(
            NpuCaptionsCheck.Reason.PROBE_TIMEOUT,
            reasonFor(DeviceNpuCaptionsCheck.BackendProbeOutcome.BIND_FAILED),
        )
        assertEquals(
            NpuCaptionsCheck.Reason.BACKEND_OPEN_FAILED,
            reasonFor(DeviceNpuCaptionsCheck.BackendProbeOutcome.OPEN_FAILED),
        )
        assertEquals(
            NpuCaptionsCheck.Reason.PROBE_TIMEOUT,
            reasonFor(DeviceNpuCaptionsCheck.BackendProbeOutcome.TIMED_OUT),
        )
    }

    @Test
    fun noAnswerIsNeverRememberedAndAskedAgain() {
        for (outcome in listOf(
            DeviceNpuCaptionsCheck.BackendProbeOutcome.TIMED_OUT,
            DeviceNpuCaptionsCheck.BackendProbeOutcome.BIND_FAILED,
        )) {
            val h = Harness(probeOutcome = outcome)
            h.check().result()
            h.probeOutcome = DeviceNpuCaptionsCheck.BackendProbeOutcome.OPENED
            assertEquals(NpuCaptionsCheck.Result.Supported, h.check().result())
            assertEquals(2, h.probeCalls)
        }
    }

    @Test
    fun aThrowingProbeIsUnsupportedNeverACrash() {
        val h = Harness(probeThrows = true)
        assertEquals(
            unconfirmed(NpuCaptionsCheck.Reason.BACKEND_OPEN_FAILED),
            h.check().result(),
        )
    }

    @Test
    fun verdictIsRememberedPerFingerprintAndVersionCode() {
        val h = Harness()
        val check = h.check()
        assertEquals(NpuCaptionsCheck.Result.Supported, check.result())
        assertEquals(NpuCaptionsCheck.Result.Supported, check.result())
        assertEquals("cached verdict must not re-probe", 1, h.probeCalls)

        h.versionCode = 13
        assertEquals(NpuCaptionsCheck.Result.Supported, check.result())
        assertEquals("new versionCode re-probes", 2, h.probeCalls)

        h.fingerprint = "fp-two"
        assertEquals(NpuCaptionsCheck.Result.Supported, check.result())
        assertEquals("new fingerprint re-probes", 3, h.probeCalls)
    }

    @Test
    fun oneUnluckyDeathIsForgottenWhenTheNextProbePasses() {
        for (outcome in listOf(
            DeviceNpuCaptionsCheck.BackendProbeOutcome.DRIVER_DIED,
            DeviceNpuCaptionsCheck.BackendProbeOutcome.OPEN_FAILED,
        )) {
            val h = Harness(probeOutcome = outcome)
            assertEquals(false, (h.check().hardwareResult() as NpuCaptionsCheck.Result.Unsupported).confirmed)
            h.appStart = "start-2"
            h.probeOutcome = DeviceNpuCaptionsCheck.BackendProbeOutcome.OPENED
            assertEquals(NpuCaptionsCheck.Result.Supported, h.check().hardwareResult())
            // The pass is remembered and the old failure no longer counts.
            h.appStart = "start-3"
            h.probeOutcome = outcome
            assertEquals(NpuCaptionsCheck.Result.Supported, h.check().hardwareResult())
            assertEquals(2, h.probeCalls)
        }
    }

    @Test
    fun failureIsRememberedOnlyAfterASecondOneAtALaterAppStart() {
        val h = Harness(probeOutcome = DeviceNpuCaptionsCheck.BackendProbeOutcome.DRIVER_DIED)
        val reason = NpuCaptionsCheck.Reason.DRIVER_UNAVAILABLE
        assertEquals(unconfirmed(reason), h.check().hardwareResult())
        assertEquals("the same app start proves nothing new", unconfirmed(reason), h.check().hardwareResult())
        h.appStart = "start-2"
        assertEquals(unsupported(reason), h.check().hardwareResult())
        assertEquals(3, h.probeCalls)
        h.appStart = "start-3"
        assertEquals(unsupported(reason), h.check().hardwareResult())
        assertEquals("remembered, not probed again", 3, h.probeCalls)
    }

    @Test
    fun aModelThatDoesNotOpenNeverMakesThePhoneUnsupported() {
        val h = Harness(probeOutcome = DeviceNpuCaptionsCheck.BackendProbeOutcome.OPEN_FAILED)
        h.check().result()
        h.appStart = "start-2"
        assertEquals(unsupported(NpuCaptionsCheck.Reason.BACKEND_OPEN_FAILED), h.check().result())
        h.probeOutcome = DeviceNpuCaptionsCheck.BackendProbeOutcome.OPENED
        assertEquals(NpuCaptionsCheck.Result.Supported, h.check().hardwareResult())
    }

    @Test
    fun cheapGatesAreNotCachedSoFilesAppearingReopenTheProbe() {
        val h = Harness(filesPresent = false)
        val check = h.check()
        assertEquals(unsupported(NpuCaptionsCheck.Reason.MODEL_FILES_MISSING), check.result())
        h.filesPresent = true
        assertEquals(NpuCaptionsCheck.Result.Supported, check.result())
        assertEquals(1, h.probeCalls)
    }

    @Test
    fun hardwareResultPassesWithoutModelFiles() {
        // Supported is a hardware verdict: no model on disk yet, the
        // switch still shows and offers the download.
        val h = Harness(filesPresent = false)
        assertEquals(NpuCaptionsCheck.Result.Supported, h.check().hardwareResult())
        assertEquals(1, h.probeCalls)
    }

    @Test
    fun hardwareResultStillNeedsArm64AndChipAndNeverProbesWithoutThem() {
        val nonArm = Harness(abis = listOf("x86_64"), filesPresent = false)
        assertEquals(unsupported(NpuCaptionsCheck.Reason.NOT_ARM64), nonArm.check().hardwareResult())
        assertEquals(0, nonArm.probeCalls)

        val noChip = Harness(soc = "SM9999", filesPresent = false)
        assertEquals(
            unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP),
            noChip.check().hardwareResult(),
        )
        assertEquals(0, noChip.probeCalls)
    }

    @Test
    fun fullResultStillRefusesMissingFilesAfterHardwarePassed() {
        val h = Harness(filesPresent = false)
        val check = h.check()
        assertEquals(NpuCaptionsCheck.Result.Supported, check.hardwareResult())
        assertEquals(unsupported(NpuCaptionsCheck.Reason.MODEL_FILES_MISSING), check.result())
        // The file gate runs before the cached verdict is consulted.
        assertEquals(1, h.probeCalls)
        h.filesPresent = true
        assertEquals(NpuCaptionsCheck.Result.Supported, check.result())
        assertEquals("the model question has its own probe", 2, h.probeCalls)
    }

    @Test
    fun hardwareVerdictReprobesWhenFingerprintOrVersionCodeChanges() {
        val h = Harness(filesPresent = false)
        val check = h.check()
        assertEquals(NpuCaptionsCheck.Result.Supported, check.hardwareResult())
        assertEquals(NpuCaptionsCheck.Result.Supported, check.hardwareResult())
        assertEquals(1, h.probeCalls)

        h.fingerprint = "fp-two"
        assertEquals(NpuCaptionsCheck.Result.Supported, check.hardwareResult())
        assertEquals("new fingerprint re-probes", 2, h.probeCalls)

        h.versionCode = 13
        assertEquals(NpuCaptionsCheck.Result.Supported, check.hardwareResult())
        assertEquals("new versionCode re-probes", 3, h.probeCalls)
    }

    @Test
    fun cacheKeyDiffersByFingerprintAndVersionCode() {
        assertTrue(
            DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-one", 12) !=
                DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-one", 13),
        )
        assertTrue(
            DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-one", 12) !=
                DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.HARDWARE, "fp-one", 12),
        )
        assertTrue(
            DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-one", 12) !=
                DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-two", 12),
        )
        assertEquals(
            DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-one", 12),
            DeviceNpuCaptionsCheck.cacheKey(DeviceNpuCaptionsCheck.MODEL, "fp-one", 12),
        )
    }
}
