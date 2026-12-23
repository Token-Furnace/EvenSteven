package org.evensteven.phone.sip

/**
 * Pure policy for the #831 D5 S25 Bluetooth-uplink capture probe.
 *
 * Evidence motivating it (S25, Android 17, SIP over BT SCO, 2026-12-22):
 * the PBX recording of the phone's uplink is EXACT digital zeros while RTP tx
 * keeps growing and the downlink is audible. The app log shows the capture
 * opened on the BT SCO input port at 48000 Hz with MMAP refused (Legacy,
 * perfMode 10), while the HAL's BT SCO headset-mic port only advertises
 * 8000/16000 Hz. From logs alone it is impossible to tell whether
 *   (a) Android/the HAL delivered zeros,
 *   (b) the platform voice processing (AEC/NS on VOICE_COMMUNICATION) removed
 *       everything, or
 *   (c) the app/SDK chain after the capture (mute, resampler, EC, AGC) zeroed it.
 *
 * The probe therefore opens its OWN short, silent AudioRecord reads (no audio
 * is played or persisted - only integer energy figures are logged) with
 * different (source, rate) pairs while the failing call is up, and this policy
 * classifies the outcome. It is debug-gated and armed only for the PBX
 * recorder extension, so it costs nothing on normal calls.
 *
 * Evidence discipline (adversarial review, #831 D5):
 *  - a row counts only when it actually ran on the Bluetooth SCO device: a
 *    MIC-source read can be routed to the built-in mic, and then it says
 *    nothing about the Bluetooth path;
 *  - a row counts only when it read at least half of the requested window: a
 *    partial read (open click, immediate error) is not energy evidence;
 *  - a verdict is never derived from a single row when a domain is missing,
 *    and the case "only the SDK's own configuration is silent" has its own
 *    verdict instead of being folded into "app chain".
 *
 * The probe is one-shot per call and debug-only; even so its figures are
 * activity metadata (loudness, speech on/off) - never content - and the PR
 * states that logcat retains them in bugreports.
 *
 * Kept free of Android types so the verdict matrix is plain JVM-testable.
 */
object CaptureProbePolicy {

    /** PBX recorder extension used by the #831 one-way uplink test (632). */
    const val RECORDER_EXTENSION: String = "632"

    /** Android capture source the probe asks for, mirrored from MediaRecorder.AudioSource. */
    enum class Source {
        /** MediaRecorder.AudioSource.VOICE_COMMUNICATION (= 7): the SDK's call capture. */
        VOICE_COMMUNICATION,

        /** MediaRecorder.AudioSource.MIC (= 1): no platform echo canceller. */
        MIC
    }

    /** One silent capture read configuration. */
    data class ProbeConfig(val source: Source, val rateHz: Int)

    /**
     * Order matters only for log readability: the SDK's own configuration first,
     * then the same rate without platform voice processing, then the HAL-native
     * narrowband rate for both sources.
     */
    val DEFAULT_CONFIGS: List<ProbeConfig> = listOf(
        ProbeConfig(Source.VOICE_COMMUNICATION, 48_000),
        ProbeConfig(Source.MIC, 48_000),
        ProbeConfig(Source.VOICE_COMMUNICATION, 8_000),
        ProbeConfig(Source.MIC, 8_000),
    )

    /** The SDK's own capture configuration in the failing evidence (source 7, 48 kHz). */
    val SDK_CONFIG: ProbeConfig = ProbeConfig(Source.VOICE_COMMUNICATION, 48_000)

    /** Capture device the probe actually got, as a privacy-safe class. */
    enum class RoutedDevice { BLUETOOTH_SCO, BUILTIN_MIC, OTHER, UNKNOWN }

    /**
     * Result of one config. [peakDbfs] is the rounded peak in dBFS
     * ([DIGITAL_SILENCE_DBFS] for an all-zero read); [zeroPercent] is the
     * rounded percentage of zero samples; [framesRead] of [expectedFrames] is
     * how much of the requested window the read returned.
     */
    data class Observation(
        val config: ProbeConfig,
        val routed: RoutedDevice,
        val peakDbfs: Int,
        val zeroPercent: Int,
        val framesRead: Int,
        val expectedFrames: Int,
    )

    /** Anything at or below this peak counts as digital silence. */
    const val DIGITAL_SILENCE_DBFS: Int = -96

    /** A peak above this is "audio was delivered" rather than residual noise. */
    const val AUDIBLE_DBFS: Int = -60

    /** What the platform delivered, from the probe rows. */
    enum class Verdict {
        /** No row is usable evidence (not on BT SCO, too short, or all dropped). */
        INCONCLUSIVE,

        /** Every usable row read digital silence: Android/the HAL delivers zeros on this device. */
        PLATFORM_DELIVERS_ZEROS,

        /**
         * VOICE_COMMUNICATION rows are silent but MIC rows (on the same BT SCO
         * device) are not: the platform voice processing (AEC/NS) is the zeroer.
         */
        VOICE_PROCESSING_ZEROES,

        /**
         * 48 kHz rows are silent but 8 kHz rows are not: the legacy 48 kHz
         * path on this device is the zeroer (the HAL only advertises 8/16 kHz
         * on the SCO mic port).
         */
        HIGH_RATE_PATH_ZEROES,

        /**
         * Only the SDK's own configuration (VOICE_COMMUNICATION at 48 kHz) is
         * silent while another configuration heard audio: the row the call
         * actually uses is the suspect, but the discriminator domains are
         * incomplete, so this is a pointer, not a proven layer.
         */
        SDK_CONFIG_ONLY_SILENT,

        /**
         * The SDK's own configuration heard audio while the PBX recorded
         * zeros: the zeroing happens after capture, in the app/SDK chain
         * (mute, EC, AGC, resampler). By elimination, never a confirmed bug.
         */
        APP_CHAIN_SUSPECT,
    }

    /**
     * Whether the probe may run for a call: debug build only, a live Bluetooth
     * route, an active call, and the PBX recorder extension as the dialed user.
     * All four must hold; every normal call is untouched and zero-cost.
     */
    fun shouldProbe(
        debugBuild: Boolean,
        routeIsBluetooth: Boolean,
        callActive: Boolean,
        dialedUser: String?,
    ): Boolean = debugBuild && routeIsBluetooth && callActive &&
        dialedUser?.trim() == RECORDER_EXTENSION

    /**
     * A row is usable evidence only when it ran on the Bluetooth SCO device and
     * read at least half of the requested window. A MIC row routed to the
     * built-in mic or a partial read must never drive a Bluetooth verdict.
     */
    fun isUsable(observation: Observation): Boolean =
        observation.routed == RoutedDevice.BLUETOOTH_SCO &&
            observation.expectedFrames > 0 &&
            observation.framesRead * 2 >= observation.expectedFrames

    /** True when [observation] delivered audio above [AUDIBLE_DBFS]. */
    fun isAudible(observation: Observation): Boolean =
        isUsable(observation) && observation.peakDbfs > AUDIBLE_DBFS

    /**
     * Classifies a probe run, most specific domain first. Every verdict but
     * INCONCLUSIVE requires usable rows (BT SCO, half-window) in the domains it
     * names; anything the matrix cannot attribute stays INCONCLUSIVE rather
     * than being blamed on the app.
     */
    fun verdict(observations: List<Observation>): Verdict {
        val usable = observations.filter { isUsable(it) }
        if (usable.isEmpty()) return Verdict.INCONCLUSIVE
        if (usable.none { isAudible(it) }) return Verdict.PLATFORM_DELIVERS_ZEROS
        val voiceComm = usable.filter { it.config.source == Source.VOICE_COMMUNICATION }
        val mic = usable.filter { it.config.source == Source.MIC }
        if (voiceComm.isNotEmpty() && mic.isNotEmpty() &&
            voiceComm.none { isAudible(it) } && mic.any { isAudible(it) }
        ) {
            return Verdict.VOICE_PROCESSING_ZEROES
        }
        val highRate = usable.filter { it.config.rateHz >= 48_000 }
        val lowRate = usable.filter { it.config.rateHz <= 16_000 }
        if (highRate.isNotEmpty() && lowRate.isNotEmpty() &&
            highRate.none { isAudible(it) } && lowRate.any { isAudible(it) }
        ) {
            return Verdict.HIGH_RATE_PATH_ZEROES
        }
        val sdkRows = usable.filter { it.config == SDK_CONFIG }
        if (sdkRows.isNotEmpty() && sdkRows.none { isAudible(it) }) {
            return Verdict.SDK_CONFIG_ONLY_SILENT
        }
        if (sdkRows.any { isAudible(it) }) return Verdict.APP_CHAIN_SUSPECT
        return Verdict.INCONCLUSIVE
    }

    /** One privacy-safe log line: source/rate classes and integer energy only. */
    fun describe(observation: Observation): String = buildString {
        append("capture_probe src=")
        append(
            when (observation.config.source) {
                Source.VOICE_COMMUNICATION -> "voice_comm"
                Source.MIC -> "mic"
            }
        )
        append(" rate=").append(observation.config.rateHz)
        append(" routed=").append(observation.routed.name.lowercase())
        append(" peak_dbfs=").append(observation.peakDbfs)
        append(" zero_pct=").append(observation.zeroPercent)
        append(" frames=").append(observation.framesRead)
        append("/").append(observation.expectedFrames)
    }
}
