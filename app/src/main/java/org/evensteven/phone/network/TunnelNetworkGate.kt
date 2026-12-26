package org.evensteven.phone.network

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.sip.MediaRelayGuard

/**
 * #1241 path-aware network-change gate.
 *
 * [tunnelOnly] is true when every enabled SIP account is a built-in-Tailscale
 * tunnel line (embedded tsnet relay/TLS). Network-change handling for such
 * phones must not touch the engine (no refresh REGISTER, no re-INVITE); mixed
 * or direct/SOCKS/SOCKS+TURN phones keep today's behavior.
 */
enum class AccountPath {
    TUNNEL,
    DIRECT,
    SOCKS,
    SOCKS_TURN,
}

object TunnelNetworkGate {

    fun accountPath(account: SipAccount): AccountPath {
        if (account.signalingProxyType == SignalingProxyType.SOCKS5 &&
            MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)
        ) {
            return AccountPath.SOCKS_TURN
        }
        if (account.signalingProxyType == SignalingProxyType.SOCKS5) {
            return AccountPath.SOCKS
        }
        if (account.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(account.domain)) {
            return AccountPath.TUNNEL
        }
        return AccountPath.DIRECT
    }

    fun tunnelOnly(accounts: List<SipAccount>): Boolean {
        val enabled = accounts.filter { it.enabled }
        if (enabled.isEmpty()) return false
        return enabled.all { accountPath(it) == AccountPath.TUNNEL }
    }
}
