package org.evensteven.phone.model

import androidx.compose.runtime.Immutable

/**
 * Live SIP/RTP diagnostic statistics for an active call (zero telemetry, read locally from liblinphone).
 */
@Immutable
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
    // Negotiated ICE state enum name only (issue #53 attribution, e.g.
    // RelayConnection/HostConnection/ReflexiveConnection/Failed), or
    // "unknown" when the engine cannot report it. Never a candidate
    // address or relay hostname.
    val iceState: String = "unknown"
)
