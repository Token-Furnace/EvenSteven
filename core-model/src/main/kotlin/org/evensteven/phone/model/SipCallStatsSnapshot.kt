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
    // True when the engine observed a new RTCP report since the previous
    // sample (#754 media-activity policy reads this as "RTCP received
    // recently"). Engines that can report an RTCP RX bandwidth leave this
    // false and use [rtcpDownloadKbps] instead; an engine with neither has
    // no RTCP evidence. Never a peer address or identity.
    val rtcpRecent: Boolean = false
)
