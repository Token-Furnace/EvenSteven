package org.evensteven.phone.sip

/**
 * Engine-agnostic audio device kinds used by SipAudioDevicePolicy (in :app).
 *
 * Derived 1:1 from the Linphone SDK's AudioDevice.Type values referenced by the
 * existing policy branches (Earpiece, Speaker, Bluetooth, Headset, Headphones, Microphone).
 * The task-specified names BLUETOOTH_A2DP, BLUETOOTH_SCO, USB are included for total mapping
 * coverage; they have no dedicated policy branch today and map to UNKNOWN-like route behavior
 * (no matching route) unless selected as a concrete device type by the engine.
 */
enum class AudioDeviceKind {
    EARPIECE,
    SPEAKER,
    BLUETOOTH,
    BLUETOOTH_A2DP,
    BLUETOOTH_SCO,
    WIRED_HEADSET,
    WIRED_HEADPHONES,
    USB,
    MICROPHONE,
    UNKNOWN
}
