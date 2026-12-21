package org.evensteven.phone.sip

/**
 * NPU-transcript spike: engine-neutral PCM tap contract shared by every SIP
 * engine adapter (Linphone, baresip) and the app-side sink above the port.
 *
 * Directions: [NEAR] is this device's own uplink (microphone -> peer),
 * [FAR] is the peer's downlink (peer -> this device's playback). A tap
 * consumer that wants per-direction call audio subscribes through these
 * callbacks; nothing here inspects or logs sample content.
 */
enum class PcmTapDirection {
    NEAR,
    FAR,
}

/**
 * Tap sink above the engine port. The engine adapter that owns a call pushes
 * decoded PCM frames here per direction; the sink is engine-neutral so both
 * engines feed the same consumer. Lifecycle: [tapStarted] before the first
 * frame of a call, [tapStopped] when the call ends (closes whatever the sink
 * opened for that call). Frames for an unknown/stopped call are dropped.
 *
 * Default-off: an engine or coordinator that has not enabled the tap never
 * calls these; a sink implementation must itself stay inert (no file I/O)
 * while disabled.
 */
interface PcmTapSink {

    /** The call identified by [callKey] began carrying audio; tap it. */
    fun tapStarted(callKey: String)

    /**
     * One decoded PCM frame for [callKey] from [direction]. [samples] are
     * 16-bit mono at the tap's negotiated rate (16 kHz for this spike);
     * ownership stays with the caller, the sink must copy what it keeps.
     */
    fun onPcmFrames(callKey: String, direction: PcmTapDirection, samples: ShortArray)

    /** The call ended; stop tapping it and close what was opened for it. */
    fun tapStopped(callKey: String)
}
