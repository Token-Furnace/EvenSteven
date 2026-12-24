package org.evensteven.phone.model

/**
 * Live SIP/RTP diagnostic statistics for an active call (zero telemetry, read locally from liblinphone).
 */
data class SipCallStatsSnapshot(
    val remotePeer: String,
    val sipCallId: String,
    val audioCodec: String,
    val audioSampleRateHz: Int,
    val videoCodec: String,
    val encryption: String,
    val downloadKbps: Float,
    val uploadKbps: Float,
    val packetsRecv: Int,
    val packetsSent: Int,
    val bytesRecv: Int,
    val bytesSent: Int,
    val lossRateRxPercent: Float,
    val lossRateTxPercent: Float,
    val discardedPackets: Int,
    val jitterMs: Float,
    val roundTripMs: Float,
    // RTCP receive bandwidth (kbps) from the engine's 1 s sliding window, 0
    // when the engine has no RTCP evidence (#754 media-activity policy reads
    // this as "RTCP received recently"). Never a peer address or identity.
    val rtcpDownloadKbps: Float = 0f,
    // Negotiated ICE state enum name only (issue #53 attribution, e.g.
    // RelayConnection/HostConnection/ReflexiveConnection/Failed), or
    // "unknown" when the engine cannot report it. Never a candidate
    // address or relay hostname.
    val iceState: String = "unknown",

    // ---- Issue #489 debug event-stream extensions ------------------------
    // Every field below is defaulted and nullable: null means "this engine
    // cannot report it", never a fabricated zero. Fields that already exist
    // above are not re-declared (audioCodec, videoCodec, jitterMs,
    // roundTripMs, downloadKbps/uploadKbps).

    /**
     * Negotiated video direction token: `SEND_RECV`/`SEND_ONLY`/`RECV_ONLY`/
     * `INACTIVE`; null when the engine cannot report it. Linphone fills it from
     * `CallParams.getVideoDirection()`.
     */
    val videoDirection: String? = null,

    /**
     * Renderer/engine frame counters. No pinned engine exposes a frame counter
     * (javap-verified absence in the pinned `CallStats` surface; the other
     * engine shim has no stats JNI), so these stay null. The in-call
     * TextureView watchdog counts frames separately for the debug event stream.
     */
    val framesSent: Long? = null,
    val framesShown: Long? = null,

    /**
     * Video fps sent/shown. Absent from both pinned engines' stats surfaces,
     * so null.
     */
    val videoFpsSent: Float? = null,
    val videoFpsShown: Float? = null,

    /**
     * Aggregate media bitrate in kbit/s across audio+video, both directions,
     * summed from every stream the engine reports. Null when nothing is
     * reported.
     */
    val bitrateKbps: Float? = null,

    /**
     * Cumulative RTP packet loss COUNT (`CallStats.getRtpCumPacketLoss`), as
     * opposed to the loss RATE percentages above. Null when unavailable.
     */
    val packetLoss: Int? = null,

    /** FIR/PLI/keyframe request counter. Not exposed by any pinned engine, so null. */
    val keyframeRequests: Long? = null,

    /**
     * End-to-end delay estimate in ms when an engine can report a distinct
     * one-way figure. No pinned engine can, so null; [roundTripMs] carries RTT.
     */
    val delayMs: Float? = null,

    /** `front`/`back`/`unknown` when the port can classify the active camera; null otherwise. */
    val cameraFacing: String? = null,

    /** Active preview/capture definition when reported (Linphone `Core.currentPreviewVideoDefinition`). */
    val cameraWidth: Int? = null,
    val cameraHeight: Int? = null,

    // True when the engine observed a new RTCP report since the previous
    // sample (#754 media-activity policy reads this as "RTCP received
    // recently"). Engines that can report an RTCP RX bandwidth leave this
    // false and use [rtcpDownloadKbps] instead; an engine with neither has
    // no RTCP evidence. Never a peer address or identity.
    val rtcpRecent: Boolean = false,

    // ---- Issue #831 G1 uplink debug figure --------------------------------
    // Mic flags read directly from the pinned Linphone 5.4.129 SDK
    // (Core.isMicEnabled, Call.getMicrophoneMuted). Null means "this engine
    // cannot report it" (the other engine today), never a guessed value.

    /** `Core.isMicEnabled()`; null when the engine cannot report it. */
    val micEnabled: Boolean? = null,

    /** `Call.getMicrophoneMuted()`; null when the engine cannot report it. */
    val microphoneMuted: Boolean? = null,

    /**
     * The engine's own rating from 0 to 5, null when it has none yet. For
     * diagnosis only: it mixes all streams and both directions, and knows
     * nothing about codecs or frozen pictures.
     */
    val engineRating: Float? = null,

    /**
     * Sound that arrived too late to be played, in percent; null when the
     * engine cannot report it — never a fabricated measured zero.
     */
    val lateRatePercent: Float? = null,

    /**
     * True when Android gives this call only silence instead of the microphone:
     * microphone access is switched off, or another app has it. Null when
     * Android shows no recording for the call.
     */
    val micSilenced: Boolean? = null,

    /** Figures of the video stream; null without video. */
    val videoStream: VideoStreamStats? = null,

    /**
     * ms since engine last observed a far-end RTCP report (observation-based,
     * see LinphoneStatsMapping.FarReportAgeTracker); null = none observed yet
     * on this call; when null or stale the far-end sending-loss figure is
     * unknown, never a measured 0. No address/identity.
     */
    val farReportAgeMs: Long? = null,

    // ---- Issue #819 telemetry 3 -------------------------------------------
    /**
     * Measured receiver interarrival jitter in ms (audio stream), kept
     * separate from [jitterMs]: [jitterMs] carries the jitter BUFFER size
     * whenever the engine has one (that is what older readers expect), and
     * the measured jitter only when it does not. Null when the engine
     * cannot report measured jitter; never a fabricated 0.
     */
    val measuredJitterMs: Float? = null,
)
