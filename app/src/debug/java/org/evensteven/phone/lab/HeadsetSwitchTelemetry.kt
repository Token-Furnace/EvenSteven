package org.evensteven.phone.lab

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.telecom.CallAudioState
import android.util.Log
import org.evensteven.phone.EvenStevenApp
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Logs what the platform and the app do around one headset switch: one JSON
 * line per event, tag [HeadsetSwitchReceiver.TAG]. Audio state is read about
 * every 50 ms and only changed fields are logged. It ends [TAIL_MS] after the
 * switch or when the next one starts. Android has no public API for the HFP
 * codec; the recording sample rate is the nearest public hint.
 */
internal class HeadsetSwitchTelemetry private constructor(
    private val app: EvenStevenApp,
    private val command: String,
) {
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile private var watched: Pair<BluetoothHeadset, BluetoothDevice>? = null
    @Volatile private var endsAt = Long.MAX_VALUE

    fun watch(headset: BluetoothHeadset, device: BluetoothDevice) {
        watched = headset to device
    }

    fun event(name: String, fields: Map<String, Any?> = emptyMap(), nanos: Long = SystemClock.elapsedRealtimeNanos()) {
        // The wall time belongs to the same instant as nanos, not to this log call.
        val age = (SystemClock.elapsedRealtimeNanos() - nanos) / 1_000_000
        Log.i(HeadsetSwitchReceiver.TAG, HeadsetSwitch.eventJson(name, command, nanos, System.currentTimeMillis() - age, fields))
    }

    fun finishSoon() {
        endsAt = SystemClock.elapsedRealtimeNanos() + TimeUnit.MILLISECONDS.toNanos(TAIL_MS)
    }

    private fun sample() {
        var before = emptyMap<String, Any?>()
        while (current === this && SystemClock.elapsedRealtimeNanos() < endsAt) {
            val nanos = SystemClock.elapsedRealtimeNanos()
            val now = snapshot()
            val changed = HeadsetSwitch.changes(before, now)
            if (changed.isNotEmpty()) event("state", changed, nanos)
            before = now
            SystemClock.sleep(SAMPLE_MS)
        }
        event(if (current === this) "end" else "superseded")
    }

    /** Every field is read on its own: one that this phone refuses must not hide the others. */
    @SuppressLint("MissingPermission")
    private fun snapshot(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        fun read(name: String, value: () -> Any?) {
            out[name] = runCatching(value).getOrElse { "error:${it.javaClass.simpleName}" }
        }
        read("mode") { audio.mode }
        if (Build.VERSION.SDK_INT >= 31) {
            read("comm_device") { audio.communicationDevice?.let(::typeName) }
            read("play_devices") {
                audio.activePlaybackConfigurations.map { it.audioDeviceInfo?.let(::typeName) ?: "unknown" }.sorted()
            }
        }
        read("rec_devices") {
            audio.activeRecordingConfigurations
                .map { "${it.audioDevice?.let(::typeName) ?: "unknown"}@${it.format.sampleRate}" }.sorted()
        }
        read("voice_call_volume") { audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL) }
        read("sco_connected") { watched?.let { (headset, device) -> headset.isAudioConnected(device) } }
        val telecom = runCatching { app.callCoordinator.cellularCallManager.inCallService?.callAudioState }.getOrNull()
        read("telecom_route") { telecom?.let { CallAudioState.audioRouteToString(it.route) } }
        read("telecom_supported") { telecom?.let { CallAudioState.audioRouteToString(it.supportedRouteMask) } }
        val call = app.callCoordinator.callState.value.primaryCall
        read("call_phase") { call?.phase?.name }
        read("app_route") { call?.audioRoute?.name }
        read("app_requested") { call?.requestedAudioRoute?.name }
        read("app_confirmed") { call?.confirmedAudioRoute?.name }
        read("app_confirmed_capture") { call?.confirmedCaptureAudioRoute?.name }
        read("app_actual_playback") { app.callCoordinator.actualAudioRoutes.value.playback?.name }
        read("app_actual_capture") { app.callCoordinator.actualAudioRoutes.value.capture?.name }
        return out
    }

    private fun typeName(device: AudioDeviceInfo): String = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin_mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
        else -> "type_${device.type}"
    }

    companion object {
        private const val SAMPLE_MS = 50L
        private const val TAIL_MS = 3_000L

        /** The switch being logged; Bluetooth broadcasts are added to it. */
        @Volatile var current: HeadsetSwitchTelemetry? = null
            private set

        fun start(app: EvenStevenApp, command: String, arrived: Long): HeadsetSwitchTelemetry {
            val telemetry = HeadsetSwitchTelemetry(app, command)
            current = telemetry
            telemetry.event("command", nanos = arrived)
            thread(name = "headset-telemetry") {
                try {
                    telemetry.sample()
                } finally {
                    synchronized(Companion) { if (current === telemetry) current = null }
                }
            }
            return telemetry
        }
    }
}
