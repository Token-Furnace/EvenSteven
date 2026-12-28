package org.evensteven.phone.service.npu

import org.evensteven.phone.service.npu.DeviceNpuCaptionsCheck.BackendProbeOutcome
import org.evensteven.phone.service.npu.DeviceNpuCaptionsCheck.SelfTestAnswer
import org.junit.Assert.assertEquals
import org.junit.Test

/** The CPU route of the support gate (#834): download offered first, then the self-test decides. */
class CpuRouteCheckTest {

    private var cpu = true
    private var soc = "SM8250"
    private var filesPresent = true
    private var hot = false
    private var selfTest = BackendProbeOutcome.OPENED
    private var load: Double? = 1.7
    private var version = 1
    private var model = "model-1"
    private var notices = 0
    private var notMeasured = 0
    private var appStart = "start-1"
    private var selfTests = 0
    private var loads = 0
    private var hardwareProbes = 0
    private val cache = MemoryNpuSupportCache()

    private fun check() = DeviceNpuCaptionsCheck(
        supportedAbis = { listOf("arm64-v8a") },
        socModel = { soc },
        fingerprint = { "fp" },
        versionCode = { version },
        modelPresent = { filesPresent },
        backendProbe = { loads++; BackendProbeOutcome.OPENED },
        cache = cache,
        hardwareProbe = { hardwareProbes++; BackendProbeOutcome.OPENED },
        appStart = { appStart },
        cpuRoute = { cpu },
        selfTest = { selfTests++; SelfTestAnswer(selfTest, load) },
        tooHot = { hot },
        subject = { model },
        onNotPassed = { notices++ },
        onNotMeasured = { notMeasured++ },
        nowMs = { 1234L },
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
    fun tooSlowIsUnsupportedAtOnceAlsoForACallAndWithoutTheModel() {
        selfTest = BackendProbeOutcome.TOO_SLOW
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
        assertEquals(1, notMeasured)
        hot = false
        assertEquals(tooSlow, check().hardwareResult())
        assertEquals(1, notMeasured)
    }

    @Test
    fun aSelfTestThatDidNotRunLeavesThePhoneSupportedAndIsAskedAgain() {
        selfTest = BackendProbeOutcome.TIMED_OUT
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(2, selfTests)
        assertEquals(2, notMeasured)
    }

    @Test
    fun aCallGetsCaptionsOnlyAfterAPassedTestAndNeverRunsItItself() {
        val notTested = NpuCaptionsCheck.Result.Unsupported(NpuCaptionsCheck.Reason.NOT_TESTED, confirmed = false)
        assertEquals(notTested, check().result())
        assertEquals(0, loads + selfTests)
        check().hardwareResult()
        assertEquals(NpuCaptionsCheck.Result.Supported, check().result())
        assertEquals(1, loads)
        assertEquals(1, selfTests)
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

    @Test
    fun anAppUpdateOrANewModelTestsAgain() {
        check().hardwareResult()
        version = 2
        assertEquals(null, check().measuredSpeed())
        check().hardwareResult()
        model = "model-2"
        check().hardwareResult()
        check().hardwareResult()
        assertEquals(3, selfTests)
    }

    @Test
    fun aPhoneThatFailedMayPassAfterTheModelChanged() {
        selfTest = BackendProbeOutcome.TOO_SLOW
        assertEquals(tooSlow, check().hardwareResult())
        model = "model-2"
        selfTest = BackendProbeOutcome.OPENED
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
    }

    @Test
    fun theMeasuredSpeedIsStoredWithTheLimitAlsoWhenTheTestFailed() {
        selfTest = BackendProbeOutcome.TOO_SLOW
        check().hardwareResult()
        assertEquals(SpeedRecord(1.7, SpeechSpeedTest.MAX_LOAD, 1234L), check().measuredSpeed())
    }

    @Test
    fun theUserIsToldOnceWhenTheTestWasRunAndNotPassed() {
        check().hardwareResult()
        model = "cut-off"
        selfTest = BackendProbeOutcome.TIMED_OUT
        check().hardwareResult()
        assertEquals(0, notices)
        model = "model-2"
        selfTest = BackendProbeOutcome.TOO_SLOW
        check().hardwareResult()
        appStart = "start-2"
        check().hardwareResult()
        assertEquals(1, notices)
    }

    @Test
    fun aNarrowMissIsTestedAgainAndCountsTheSecondTime() {
        selfTest = BackendProbeOutcome.TOO_SLOW
        load = SpeechSpeedTest.MAX_LOAD * 1.1
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(0, notices)
        assertEquals(1, notMeasured)
        assertEquals(NpuCaptionsCheck.Reason.NOT_TESTED, (check().result() as NpuCaptionsCheck.Result.Unsupported).reason)
        assertEquals(tooSlow, check().hardwareResult())
        assertEquals(1, notices)
        assertEquals(2, selfTests)
    }

    @Test
    fun aNarrowMissFollowedByAPassIsAPass() {
        selfTest = BackendProbeOutcome.TOO_SLOW
        load = SpeechSpeedTest.MAX_LOAD * 1.1
        check().hardwareResult()
        selfTest = BackendProbeOutcome.OPENED
        assertEquals(NpuCaptionsCheck.Result.Supported, check().hardwareResult())
        assertEquals(NpuCaptionsCheck.Result.Supported, check().result())
        assertEquals(0, notices)
    }

    @Test
    fun aSpeedRecordSurvivesStorageAndABrokenOneIsNoRecord() {
        val record = SpeedRecord(0.43, 0.5, 99L)
        assertEquals(record, SpeedRecord.decode(record.encode()))
        assertEquals(null, SpeedRecord.decode(null))
        assertEquals(null, SpeedRecord.decode("0.43;x;99"))
    }
}
