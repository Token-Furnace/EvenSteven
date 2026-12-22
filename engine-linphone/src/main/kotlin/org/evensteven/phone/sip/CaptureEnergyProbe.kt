package org.evensteven.phone.sip

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * #831 D5 debug capture probe for the S25 Bluetooth-uplink zeros.
 *
 * While a Bluetooth SIP call to the PBX recorder extension is up, it makes a
 * few SHORT, SILENT reads of the microphone with different (source, rate)
 * pairs and logs integer energy figures only:
 *
 *   capture_probe src=voice_comm rate=48000 routed=bluetooth_sco peak_dbfs=-96 zero_pct=100 frames=12000
 *   capture_probe verdict=PLATFORM_DELIVERS_ZEROS
 *
 * It never plays audio, never writes samples to disk or log, and is created
 * only by [LinphoneEngine] when [CaptureProbePolicy.shouldProbe] holds (debug
 * build, Bluetooth route, live call, PBX recorder extension). On every normal
 * call nothing here runs and nothing is allocated.
 *
 * The rows separate "Android delivered zeros" (all rows silent or all
 * voice-communication rows silent) from "the app chain zeroed it" (the probe
 * heard audio while the PBX recorded zeros). See [CaptureProbePolicy] for the
 * verdict matrix.
 *
 * A row is dropped (never reported as silence) when the platform silences
 * THIS client for concurrency reasons ([AudioRecordingConfiguration.isClientSilenced])
 * or the stream cannot be opened/read: that is INCONCLUSIVE, not evidence.
 */
internal class CaptureEnergyProbe(
    private val log: (String) -> Unit,
    private val readMillis: Int = READ_MILLIS,
) {

    /** Runs every config once, logs each row and the final verdict. */
    fun run(configs: List<CaptureProbePolicy.ProbeConfig> = CaptureProbePolicy.DEFAULT_CONFIGS) {
        val observations = ArrayList<CaptureProbePolicy.Observation>(configs.size)
        for (config in configs) {
            val observation = measure(config)
            if (observation != null) {
                observations.add(observation)
                log(CaptureProbePolicy.describe(observation))
            } else {
                log(
                    "capture_probe src=${config.source.name.lowercase()} rate=${config.rateHz}" +
                        " unavailable=true dropped"
                )
            }
        }
        log("capture_probe verdict=${CaptureProbePolicy.verdict(observations).name}")
    }

    private fun measure(config: CaptureProbePolicy.ProbeConfig): CaptureProbePolicy.Observation? =
        runCatching {
            val source = when (config.source) {
                CaptureProbePolicy.Source.VOICE_COMMUNICATION ->
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION
                CaptureProbePolicy.Source.MIC -> MediaRecorder.AudioSource.MIC
            }
            val minBytes = AudioRecord.getMinBufferSize(
                config.rateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBytes <= 0) return@runCatching null
            val frames = config.rateHz * readMillis / 1000
            val bufferBytes = maxOf(minBytes * 2, frames * 2)
            val record = AudioRecord(
                source,
                config.rateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes
            )
            try {
                if (record.state != AudioRecord.STATE_INITIALIZED) return@runCatching null
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return@runCatching null
                val routed = routedDeviceOf(record)
                val samples = ShortArray(frames)
                var read = 0
                while (read < frames) {
                    val n = record.read(samples, read, frames - read)
                    if (n <= 0) break
                    read += n
                }
                val silenced = runCatching {
                    record.activeRecordingConfiguration?.isClientSilenced ?: false
                }.getOrDefault(false)
                if (silenced) {
                    log("capture_probe src=${config.source.name.lowercase()} rate=${config.rateHz} silenced=true dropped")
                    return@runCatching null
                }
                CaptureProbePolicy.Observation(
                    config = config,
                    routed = routed,
                    peakDbfs = CaptureEnergyMath.peakDbfs(samples, read),
                    zeroPercent = CaptureEnergyMath.zeroPercent(samples, read),
                    framesRead = read,
                    expectedFrames = frames,
                )
            } finally {
                runCatching { record.stop() }
                record.release()
            }
        }.getOrNull()

    /** Privacy-safe class of the device the probe actually got (type only, never id/address). */
    private fun routedDeviceOf(record: AudioRecord): CaptureProbePolicy.RoutedDevice {
        val type = runCatching { record.routedDevice?.type }.getOrNull() ?: return CaptureProbePolicy.RoutedDevice.UNKNOWN
        return when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET -> CaptureProbePolicy.RoutedDevice.BLUETOOTH_SCO
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> CaptureProbePolicy.RoutedDevice.BUILTIN_MIC
            else -> CaptureProbePolicy.RoutedDevice.OTHER
        }
    }

    private companion object {
        /** Short enough to be inaudible in cost, long enough for a stable peak. */
        const val READ_MILLIS = 250
    }
}
