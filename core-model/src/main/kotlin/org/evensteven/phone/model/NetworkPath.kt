package org.evensteven.phone.model

/**
 * How one SIP line reaches its server; chosen per line in its setup (#52, #53). Lines on different
 * paths work side by side, and a line never falls back to another path. The choice is not stored
 * separately: it is read from the line's own settings, so a line of an older version keeps its path.
 */
enum class NetworkPath { DIRECT, TAILSCALE, SOCKS_TURN }

/** SOCKS5 comes first because the engines let it win over built-in Tailscale. */
val SipAccount.networkPath: NetworkPath
    get() = when {
        signalingProxyType == SignalingProxyType.SOCKS5 ||
            mediaRelayPolicy == MediaRelayPolicy.RELAY_ONLY -> NetworkPath.SOCKS_TURN
        useEmbeddedTailscale -> NetworkPath.TAILSCALE
        else -> NetworkPath.DIRECT
    }

/**
 * A line of an older version with SOCKS5 but no required TURN server: it signs in through SOCKS5
 * and its audio goes over the phone's own network. It keeps working, with a warning on screen.
 */
val SipAccount.audioBypassesPath: Boolean
    get() = signalingProxyType == SignalingProxyType.SOCKS5 && mediaRelayPolicy != MediaRelayPolicy.RELAY_ONLY

/**
 * The line on [path]. Server settings stay stored, so changing back restores them. SOCKS+TURN
 * always requires the relay, except with [keepDirectAudio] for a line where [audioBypassesPath].
 */
fun SipAccount.onNetworkPath(path: NetworkPath, keepDirectAudio: Boolean = false): SipAccount {
    val socks = path == NetworkPath.SOCKS_TURN
    return copy(
        useEmbeddedTailscale = path == NetworkPath.TAILSCALE,
        signalingProxyType = if (socks) SignalingProxyType.SOCKS5 else SignalingProxyType.NONE,
        mediaRelayPolicy = when {
            !socks -> MediaRelayPolicy.OFF
            keepDirectAudio && audioBypassesPath -> mediaRelayPolicy
            else -> MediaRelayPolicy.RELAY_ONLY
        },
    )
}
