package org.evensteven.phone.service

import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import org.evensteven.phone.model.AudioRoute

/**
 * Playback/capture route the Android audio stack reports for the live voice
 * stream (#56). A null side means "no actual device known": the display keeps
 * the engine-confirmed value for that side instead of guessing.
 */
data class ActualAudioRoutes(
    val playback: AudioRoute? = null,
    val capture: AudioRoute? = null
) {
    val hasData: Boolean get() = playback != null || capture != null
}

/**
 * Everything the pure mapping needs from the platform, as plain values. Built
 * from [AudioManager] by [ActualAudioRouteProvider]; tests construct it
 * directly and never touch an Android object.
 */
data class ActualAudioSnapshot(
    val communicationType: Int? = null,
    val communicationIsSink: Boolean = false,
    val communicationIsSource: Boolean = false,
    val voiceOutputTypes: List<Int> = emptyList(),
    val voiceInputTypes: List<Int> = emptyList()
)

/**
 * Pure mapping from `android.media.AudioDeviceInfo` type ints to the core
 * [AudioRoute]. Only compile-time int constants are referenced, so plain JVM
 * tests exercise it without an Android runtime.
 */
object ActualAudioRouteMapping {

    /**
     * Playback class of a device type, or null when the type has no route
     * class. `TYPE_DEFAULT` does not exist on `AudioDeviceInfo` (verified with
     * javap against android.jar); the default/unknown type is `TYPE_UNKNOWN`,
     * which falls through to null like every other unmapped type.
     */
    fun playback(deviceType: Int): AudioRoute? = when (deviceType) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID -> AudioRoute.BLUETOOTH
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> AudioRoute.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioRoute.WIRED_HEADSET
        // AudioRoute has no USB entry: a USB headset/DAC is closest to the
        // external wired-headset class.
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> AudioRoute.WIRED_HEADSET
        else -> null
    }

    /**
     * Capture class of a device type. [AudioRoute] has no microphone entry:
     * the built-in microphone is not a distinct routable class (it is the
     * capture side of the handset), so `TYPE_BUILTIN_MIC` maps to null and is
     * never fabricated into a capture route. Unknown types are null too.
     */
    fun capture(deviceType: Int): AudioRoute? = when (deviceType) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID -> AudioRoute.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioRoute.WIRED_HEADSET
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> AudioRoute.WIRED_HEADSET
        else -> null
    }

    /**
     * Resolve a platform snapshot. The active communication device is the
     * applied truth and wins over the per-usage voice-stream list; each side
     * is resolved independently.
     */
    fun routes(snapshot: ActualAudioSnapshot): ActualAudioRoutes = ActualAudioRoutes(
        playback = snapshot.communicationType
            ?.takeIf { snapshot.communicationIsSink }
            ?.let(::playback)
            ?: snapshot.voiceOutputTypes.firstNotNullOfOrNull(::playback),
        capture = snapshot.communicationType
            ?.takeIf { snapshot.communicationIsSource }
            ?.let(::capture)
            ?: snapshot.voiceInputTypes.firstNotNullOfOrNull(::capture)
    )
}

/**
 * Registration seam for the platform device-callback observation (#56 slice 3).
 * Production wraps [AudioManager]; tests inject a fake so register/unregister
 * counting, failure swallowing and stale-callback dispatch run on a plain JVM.
 */
interface AudioDeviceCallbackRegistrar {
    /** Register [callback]; true while registration holds. Failures resolve to false. */
    fun register(callback: AudioDeviceCallback): Boolean

    /** Unregister [callback]; failures are swallowed. */
    fun unregister(callback: AudioDeviceCallback)
}

/** Production [AudioDeviceCallbackRegistrar]: delegates to [AudioManager] exactly as before. */
private class AudioManagerDeviceCallbackRegistrar(
    private val audioManager: AudioManager?
) : AudioDeviceCallbackRegistrar {
    override fun register(callback: AudioDeviceCallback): Boolean =
        audioManager?.let { manager ->
            runCatching {
                manager.registerAudioDeviceCallback(callback, null)
                true
            }.getOrDefault(false)
        } ?: false

    override fun unregister(callback: AudioDeviceCallback) {
        audioManager?.let { manager -> runCatching { manager.unregisterAudioDeviceCallback(callback) } }
    }
}

/**
 * Observes Android audio device state for the duration of a call and reports
 * the actual playback/capture route on every change (#56). Engine-neutral: it
 * only reads the platform, never asks Linphone or baresip.
 *
 * Failures (no [AudioManager], API level without the device APIs) resolve to
 * [ActualAudioRoutes] with null sides, so callers keep the existing
 * engine-confirmed values - no behavior regression.
 */
class ActualAudioRouteProvider(
    private val registrar: AudioDeviceCallbackRegistrar?,
    /**
     * Platform read seam: production reads [AudioManager]; tests inject a
     * fake snapshot so the provider contract runs on a plain JVM.
     */
    private val snapshotSource: () -> ActualAudioSnapshot = { platformSnapshot(null) },
    private val onRoutes: (ActualAudioRoutes) -> Unit
) {
    /** AudioManager-backed constructor: the pre-seam production shape, unchanged. */
    constructor(
        audioManager: AudioManager?,
        snapshotSource: () -> ActualAudioSnapshot = { platformSnapshot(audioManager) },
        onRoutes: (ActualAudioRoutes) -> Unit
    ) : this(
        registrar = if (audioManager != null) AudioManagerDeviceCallbackRegistrar(audioManager) else null,
        snapshotSource = snapshotSource,
        onRoutes = onRoutes
    )

    private var registered = false

    // Starts at the empty route: the coordinator state starts empty too, so an
    // initial sample (or a stop without a prior sample) reports nothing.
    private var last: ActualAudioRoutes = ActualAudioRoutes()

    // Lazy: constructing an AudioDeviceCallback touches the Android runtime,
    // which the plain-JVM mapping/fallback tests do not have.
    private val callback: AudioDeviceCallback by lazy {
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                sample()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                sample()
            }
        }
    }

    // Stale-callback guard: a queued AudioDeviceCallback after stop() must not
    // resurrect actual routes for a dead call.
    @Volatile private var active = false

    /** Begin observing device changes and publish the current route. Idempotent. */
    fun start() {
        active = true
        val r = registrar
        if (r != null && !registered) {
            registered = runCatching { r.register(callback) }.getOrDefault(false)
        }
        sample()
    }

    /** Stop observing and clear the actual route so callers fall back. Idempotent. */
    fun stop() {
        active = false
        if (registered) {
            runCatching { registrar?.unregister(callback) }
        }
        registered = false
        publish(ActualAudioRoutes(), force = true)
    }

    /** Read the current route and publish it. Never throws. */
    fun sample(): ActualAudioRoutes {
        if (!active) return last
        val routes = runCatching { ActualAudioRouteMapping.routes(snapshotSource()) }
            .getOrElse { ActualAudioRoutes() }
        publish(routes)
        return routes
    }

    private fun publish(routes: ActualAudioRoutes, force: Boolean = false) {
        if (!active && !force) return
        if (routes == last) return
        last = routes
        onRoutes(routes)
    }
}

/**
 * Reads the Android audio stack once. communicationDevice is API 31+; below
 * it the applied device is not observable here, so both sides stay unknown
 * and the engine-confirmed values remain in charge. Only API 33+ exposes the
 * per-usage voice-stream devices.
 */
private fun platformSnapshot(audioManager: AudioManager?): ActualAudioSnapshot {
    val manager = audioManager ?: return ActualAudioSnapshot()
    // Each read guarded separately: a throwing voice-stream read must not
    // discard a successfully read communication device (and vice versa).
    val communication = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) manager.communicationDevice else null
    }.getOrNull()
    val voiceDevices = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getAudioDevicesForAttributes(voiceAttributes()).toList()
        } else {
            emptyList()
        }
    }.getOrDefault(emptyList())
    return ActualAudioSnapshot(
        communicationType = communication?.type,
        communicationIsSink = communication?.isSink == true,
        communicationIsSource = communication?.isSource == true,
        voiceOutputTypes = voiceDevices.filter { it.isSink }.map { it.type },
        voiceInputTypes = voiceDevices.filter { it.isSource }.map { it.type }
    )
}

// Built on demand only: a static AudioAttributes would initialize on class
// load and break plain-JVM tests.
private fun voiceAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
    .build()
