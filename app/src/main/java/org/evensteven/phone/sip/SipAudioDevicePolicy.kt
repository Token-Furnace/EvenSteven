package org.evensteven.phone.sip

import org.linphone.core.AudioDevice
import org.evensteven.phone.model.AudioRoute

/**
 * Pure selection policy that maps a user-facing [AudioRoute] onto a Linphone playback device
 * AND a matching capture device.
 *
 * liblinphone exposes Bluetooth / wired headsets as two separate [AudioDevice] entries of the
 * same type (one with CapabilityPlay, one with CapabilityRecord). Selecting only the playback
 * device moves the Android communication output (e.g. bt_sco) but leaves the SIP AudioRecord on
 * the built-in microphone. Both must be selected explicitly, output first.
 *
 * Kept free of Core/Call so it can be unit-tested without a running SDK.
 */
internal object SipAudioDevicePolicy {

    data class Selection<D>(
        /** Playback device for the route, or null when the route has no playback device at all. */
        val output: D?,
        /** Capture device to apply, or null when nothing record-capable exists. */
        val input: D?,
        /** True when [input] is the paired capture device of the requested route (not a fallback). */
        val inputMatchesRoute: Boolean
    )

    fun outputTypes(route: AudioRoute): Set<AudioDevice.Type> = when (route) {
        AudioRoute.EARPIECE -> setOf(AudioDevice.Type.Earpiece)
        AudioRoute.SPEAKER -> setOf(AudioDevice.Type.Speaker)
        AudioRoute.BLUETOOTH -> setOf(AudioDevice.Type.Bluetooth)
        AudioRoute.WIRED_HEADSET -> setOf(AudioDevice.Type.Headset, AudioDevice.Type.Headphones)
    }

    /** Capture device types that belong to the route (SCO microphone, wired headset microphone). */
    fun inputTypes(route: AudioRoute): Set<AudioDevice.Type> = when (route) {
        AudioRoute.EARPIECE, AudioRoute.SPEAKER -> setOf(AudioDevice.Type.Microphone)
        AudioRoute.BLUETOOTH -> setOf(AudioDevice.Type.Bluetooth)
        AudioRoute.WIRED_HEADSET -> setOf(AudioDevice.Type.Headset)
    }

    /**
     * Picks playback + capture devices for [route] from [devices].
     *
     * Preserve the current output when it is still available on the requested route.
     * Use a full-duplex device directly, or match separate headset endpoints by their
     * SDK driver and product name only when that pairing is unambiguous.
     */
    fun <D> select(
        route: AudioRoute,
        devices: List<D>,
        typeOf: (D) -> AudioDevice.Type,
        canPlay: (D) -> Boolean,
        canRecord: (D) -> Boolean,
        idOf: (D) -> String,
        headsetKey: (D) -> Pair<String, String>,
        currentOutputId: String? = null
    ): Selection<D> {
        val outTypes = outputTypes(route)
        val outputs = devices.filter { typeOf(it) in outTypes && canPlay(it) }
        val output = outputs.firstOrNull { idOf(it) == currentOutputId } ?: outputs.firstOrNull()
            ?: return Selection(null, null, inputMatchesRoute = false)
        val inTypes = inputTypes(route)
        val inputs = devices.filter { typeOf(it) in inTypes && canRecord(it) }
        val pairedInput = when (route) {
            AudioRoute.EARPIECE, AudioRoute.SPEAKER -> inputs.firstOrNull()
            AudioRoute.BLUETOOTH, AudioRoute.WIRED_HEADSET -> when {
                typeOf(output) in inTypes && canRecord(output) -> output
                typeOf(output) !in inTypes -> null
                else -> {
                    val key = headsetKey(output)
                    // Two missing identifiers do not establish that the endpoints belong together.
                    if (key.first.isBlank() || key.second.isBlank() ||
                        outputs.count { headsetKey(it) == key } != 1
                    ) {
                        null
                    } else {
                        inputs.singleOrNull { typeOf(it) == typeOf(output) && headsetKey(it) == key }
                    }
                }
            }
        }
        if (pairedInput != null) {
            return Selection(output, pairedInput, inputMatchesRoute = true)
        }
        val fallbackInput = devices.firstOrNull {
            typeOf(it) == AudioDevice.Type.Microphone && canRecord(it)
        }
        return Selection(output, fallbackInput, inputMatchesRoute = false)
    }
}
