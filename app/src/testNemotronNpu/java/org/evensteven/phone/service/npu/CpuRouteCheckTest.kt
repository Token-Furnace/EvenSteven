package org.evensteven.phone.service.npu

import org.evensteven.phone.service.npu.DeviceNpuCaptionsCheck.BackendProbeOutcome
import org.junit.Assert.assertEquals
import org.junit.Test

/** The CPU route of the support gate (#834): download offered first, then the self-test decides. */
class CpuRouteCheckTest {

    private var cpu = true
    private var soc = "SM8250"
    private var filesPresent = true
    private var hot = false
    private var selfTest = BackendProbeOutcome.OPENED
    private var appStart = "start-1"
    private var selfTests = 0
    private var loads = 0
    private var hardwareProbes = 0
    private val cache = MemoryNpuSupportCache()

    private fun check() = DeviceNpuCaptionsCheck(
        supportedAbis = { listOf("arm64-v8a") },
        socModel = { soc },
        fingerprint = { "fp" },
        versionCode = { 1 },
        modelPresent = { filesPresent },
        backendProbe = { loads++; BackendProbeOutcome.OPENED },
        cache = cache,
        hardwareProbe = { hardwareProbes++; BackendProbeOutcome.OPENED },
        appStart = { appStart },
        cpuRoute = { cpu },
        selfTest = { selfTests++; selfTest },
        tooHot = { hot },
    )

    private val tooSlow = NpuCaptionsCheck.Result.Unsupported(NpuCaptionsCheck.Reason.TOO_SLOW)

    @Test
    fun withoutTheModelThePhoneIsSupportedSoTheDownloadCanBeOffered() {
        filesPresent = false
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(0, selfTests + hardwareProbes)
    }

    @Test
    fun aPassedSelfTestIsRememberedAndRunsOnce() {
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(1, selfTests)
        assertEquals(0, hardwareProbes)
    }

    @Test
    fun tooSlowAtTwoStartsIsUnsupportedAlsoForACallAndWithoutTheModel() {
        selfTest = BackendProbeOutcome.TOO_SLOW
        assertEquals(tooSlow.copy(confirmed = false), check().hardwareResult())
        appStart = "start-2"
        assertEquals(tooSlow, check().hardwareResult())
        assertEquals(tooSlow, check().result())
        filesPresent = false
        assertEquals(tooSlow, check().hardwareResult())
        assertEquals(0, loads)
    }

    @Test
    fun aHotPhoneIsNotMeasuredAndNothingIsRemembered() {
        hot = true
        selfTest = BackendProbeOutcome.TOO_SLOW
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(0, selfTests)
        hot = false
        assertEquals(tooSlow.copy(confirmed = false), check().hardwareResult())
    }

    @Test
    fun aSelfTestThatDidNotRunLeavesThePhoneSupportedAndIsAskedAgain() {
        selfTest = BackendProbeOutcome.TIMED_OUT
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(2, selfTests)
    }

    @Test
    fun theCallsQuestionNeverRunsTheSelfTest() {
        assertEquals(NpuCaptionsCheck.Result.Supported, check().result())
        assertEquals(1, loads)
        assertEquals(0, selfTests)
    }

    @Test
    fun withTheRouteOffAChipWithoutAModelStaysUnsupported() {
        cpu = false
        val none = NpuCaptionsCheck.Result.Unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP)
        assertEquals(none, check().hardwareResult())
        assertEquals(none, check().result())
        assertEquals(0, selfTests + loads + hardwareProbes)
    }

    @Test
    fun anNpuChipNeverTakesTheCpuRoute() {
        soc = "SM8750"
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(1, hardwareProbes)
        assertEquals(0, selfTests)
    }
}
