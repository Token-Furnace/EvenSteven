package org.evensteven.phone.sip

import org.evensteven.phone.sip.CaptureProbePolicy.Observation
import org.evensteven.phone.sip.CaptureProbePolicy.ProbeConfig
import org.evensteven.phone.sip.CaptureProbePolicy.RoutedDevice
import org.evensteven.phone.sip.CaptureProbePolicy.Source
import org.evensteven.phone.sip.CaptureProbePolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #831 D5: verdict matrix, evidence gates and the descriptor of the capture probe. */
class CaptureProbePolicyTest {

    private val vc48 = ProbeConfig(Source.VOICE_COMMUNICATION, 48_000)
    private val mic48 = ProbeConfig(Source.MIC, 48_000)
    private val vc8 = ProbeConfig(Source.VOICE_COMMUNICATION, 8_000)
    private val mic8 = ProbeConfig(Source.MIC, 8_000)

    private fun expected(config: ProbeConfig): Int = config.rateHz / 4 // 250 ms read

    private fun obs(
        config: ProbeConfig,
        peak: Int,
        frames: Int = expected(config),
        routed: RoutedDevice = RoutedDevice.BLUETOOTH_SCO,
        zeroPercent: Int = if (peak <= -96) 100 else 8,
    ) = Observation(
        config = config,
        routed = routed,
        peakDbfs = peak,
        zeroPercent = zeroPercent,
        framesRead = frames,
        expectedFrames = expected(config),
    )

    @Test
    fun probeGate_needsEveryCondition() {
        assertTrue(CaptureProbePolicy.shouldProbe(true, true, true, "632"))
        assertTrue("dialed user is normalized", CaptureProbePolicy.shouldProbe(true, true, true, " 632 "))
        assertFalse("release build never probes", CaptureProbePolicy.shouldProbe(false, true, true, "632"))
        assertFalse("no probe off Bluetooth", CaptureProbePolicy.shouldProbe(true, false, true, "632"))
        assertFalse("no probe without a live call", CaptureProbePolicy.shouldProbe(true, true, false, "632"))
        assertFalse("no probe for other targets", CaptureProbePolicy.shouldProbe(true, true, true, "631"))
        assertFalse("prefix is not the recorder ext", CaptureProbePolicy.shouldProbe(true, true, true, "6321"))
        assertFalse("null target", CaptureProbePolicy.shouldProbe(true, true, true, null))
    }

    @Test
    fun silenceThreshold_isStrictlyAboveMinus60() {
        assertFalse(CaptureProbePolicy.isAudible(obs(vc48, -60)))
        assertTrue(CaptureProbePolicy.isAudible(obs(vc48, -59)))
        assertFalse(CaptureProbePolicy.isAudible(obs(vc48, CaptureProbePolicy.DIGITAL_SILENCE_DBFS)))
    }

    @Test
    fun rowsOffTheBluetoothDevice_areNotEvidence() {
        val builtin = obs(mic48, -10, routed = RoutedDevice.BUILTIN_MIC)
        assertFalse(CaptureProbePolicy.isUsable(builtin))
        assertFalse(CaptureProbePolicy.isAudible(builtin))
        // VC rows silent, MIC row audible but on the builtin mic: no voice-processing claim.
        val rows = listOf(obs(vc48, -96), builtin, obs(vc8, -96))
        assertEquals(Verdict.PLATFORM_DELIVERS_ZEROS, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun partialReads_areNotEvidence() {
        val partial = obs(vc48, -10, frames = expected(vc48) / 2 - 1)
        assertFalse(CaptureProbePolicy.isUsable(partial))
        assertFalse(CaptureProbePolicy.isAudible(partial))
        assertEquals(
            Verdict.INCONCLUSIVE,
            CaptureProbePolicy.verdict(listOf(partial))
        )
    }

    @Test
    fun unusableRows_neverClassify() {
        assertEquals(Verdict.INCONCLUSIVE, CaptureProbePolicy.verdict(emptyList()))
        assertEquals(
            Verdict.INCONCLUSIVE,
            CaptureProbePolicy.verdict(listOf(obs(vc48, -96, frames = 0), obs(mic48, -96, frames = 0)))
        )
    }

    @Test
    fun everyConfigSilent_meansThePlatformDeliveredZeros() {
        val rows = listOf(obs(vc48, -96), obs(mic48, -96), obs(vc8, -96), obs(mic8, -96))
        assertEquals(Verdict.PLATFORM_DELIVERS_ZEROS, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun voiceCommunicationSilentButMicAudible_meansPlatformVoiceProcessing() {
        val rows = listOf(obs(vc48, -96), obs(mic48, -20), obs(vc8, -96), obs(mic8, -22))
        assertEquals(Verdict.VOICE_PROCESSING_ZEROES, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun onlyHighRateSilent_meansThe48kLegacyPath() {
        val rows = listOf(obs(vc48, -96), obs(mic48, -96), obs(vc8, -18), obs(mic8, -20))
        assertEquals(Verdict.HIGH_RATE_PATH_ZEROES, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun onlyTheSdkConfigSilent_isItsOwnPointerVerdict() {
        // VC48 silent, but VC8 audible and MIC48 audible: neither domain is complete.
        val rows = listOf(obs(vc48, -96), obs(mic48, -20), obs(vc8, -25), obs(mic8, -96))
        assertEquals(Verdict.SDK_CONFIG_ONLY_SILENT, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun sdkConfigAudible_pointsAtTheChainAfterCapture() {
        val rows = listOf(obs(vc48, -30), obs(mic48, -96), obs(vc8, -96), obs(mic8, -96))
        assertEquals(Verdict.APP_CHAIN_SUSPECT, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun audibleOnlyOutsideTheSdkConfig_staysInconclusive() {
        // Only a MIC8 row is usable and it heard audio: no VC row, no 48k row.
        assertEquals(
            Verdict.INCONCLUSIVE,
            CaptureProbePolicy.verdict(listOf(obs(mic8, -20)))
        )
    }

    @Test
    fun noMicRows_neverClaimsVoiceProcessing() {
        val rows = listOf(obs(vc48, -96), obs(vc8, -18))
        assertEquals(Verdict.HIGH_RATE_PATH_ZEROES, CaptureProbePolicy.verdict(rows))
    }

    @Test
    fun describe_carriesOnlyIntegerEnergyAndDeviceClass() {
        val line = CaptureProbePolicy.describe(
            Observation(vc48, RoutedDevice.BLUETOOTH_SCO, -18, 4, 12_000, 12_000)
        )
        assertEquals(
            "capture_probe src=voice_comm rate=48000 routed=bluetooth_sco peak_dbfs=-18 zero_pct=4 frames=12000/12000",
            line
        )
    }
}
