package org.evensteven.phone.sip

/**
 * Engine-neutral PCM tap contract shared by every SIP engine adapter
 * (Linphone, baresip) and the app-side sink above the port (#834).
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
 * [onPcmFrames] carries the observed [sampleRateHz] of the frame: the tap
 * seam must never assume 16 kHz (codec rates vary: 8 kHz G711, 16 kHz G722,
 * 48 kHz Opus). Resampling to the decoder rate happens downstream on the
 * consumer thread, never on the audio thread.
 *
 * Control callbacks ([tapPaused], [tapResumed], [tapNearMuted]) have no-op
 * defaults so engines that do not implement them still compile; a sink that
 * does care overrides them. Pause is per direction and per call; mute applies
 * to the NEAR leg only (privacy: a muted microphone is never transcribed,
 * FAR is unaffected).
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
     * 16-bit mono at [sampleRateHz]; ownership stays with the caller, the sink
     * must copy what it keeps.
     */
    fun onPcmFrames(
        callKey: String,
        direction: PcmTapDirection,
        samples: ShortArray,
        sampleRateHz: Int,
    )

    /** The call ended; stop tapping it and close what was opened for it. */
    fun tapStopped(callKey: String)

    /** Media for this direction is paused (hold, SIM interruption, ...). */
    fun tapPaused(callKey: String, direction: PcmTapDirection) {}

    /** Media for this direction may flow again after a pause. */
    fun tapResumed(callKey: String, direction: PcmTapDirection) {}

    /**
     * An externally detected discontinuity on [direction]: [droppedSamples]
     * were lost before they could be enqueued (for example an overflow of a
     * native staging ring below this sink). The sink expresses it as one gap
     * so the decoder resets; [sampleRateHz] is the rate of the lost span.
     * Default no-op: an engine without such a ring never calls it.
     */
    fun tapGap(callKey: String, direction: PcmTapDirection, droppedSamples: Long, sampleRateHz: Int) {}

    /**
     * The engine seam itself lost [droppedSamples] samples for [direction]
     * before they reached the sink (e.g. a native hand-off ring overflow).
     * The decoder must treat it as a discontinuity and never stitch audio
     * across it. Default no-op: engines that cannot drop do not call it.
     */
    fun tapDropped(
        callKey: String,
        direction: PcmTapDirection,
        droppedSamples: Long,
        sampleRateHz: Int,
    ) {}

    /**
     * The microphone mute changed. While [muted] the NEAR direction must not
     * be transcribed; FAR keeps flowing.
     */
    fun tapNearMuted(callKey: String, muted: Boolean) {}
}
