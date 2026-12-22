package org.evensteven.phone.sip

/**
 * Media-rate setup decisions for the Linphone engine (issues: adaptive-rate
 * audio-stop defect found by claude-s20, 2026-12-19).
 *
 * Device evidence: on voip.ms calls (direct and relayed) the far end stops
 * hearing the phone after 35-130 s while the app shows a healthy call.
 * Send rate drops 50 -> 25 packets/s at identical bitrate: Linphone's
 * adaptive rate control (ARC) switched G.711 from 20 ms to 40 ms packets,
 * and the far end drops/silences the 40 ms stream. With ARC off: steady
 * 50 packets/s both ways for full calls. Hold/resume also restored audio
 * (renegotiation reset packetization), matching the ARC mechanism.
 *
 * SDK 5.4.129 exposes ONE core-global switch (`adaptive_rate_control` /
 * `setAdaptiveRateControlEnabled`); there is no per-codec or per-call
 * variant in the CallParams/Core API. For fixed-rate codecs (PCMU/PCMA)
 * ARC's only lever is packetization, which providers mishandle, so ARC is
 * off globally. Video keeps its separate adaptive jitter compensation
 * (explicitly enabled below); video encoding rate adaptation driven by ARC
 * is the accepted trade-off, documented here rather than silently dropped.
 *
 * Baresip parity: baresip packetizes audio at the account `ptime`
 * (default 20 ms, fixed; its "adaptive" mode is the RX jitter buffer), so
 * both engines send fixed 20 ms audio packets by default.
 *
 * Pure constants (no Android/SDK types) so the setup decision is
 * unit-testable; LinphoneEngine applies them to the core at construction.
 */
internal object LinphoneMediaRatePolicy {

    /** ARC off: fixed 20 ms audio packetization (see class KDoc). */
    const val ENABLE_ADAPTIVE_RATE_CONTROL: Boolean = false

    /** Video adaptive jitter compensation stays ON (separate RC-driven lever). */
    const val ENABLE_VIDEO_ADAPTIVE_JITTCOMP: Boolean = true
}
