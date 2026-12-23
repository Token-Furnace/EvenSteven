package org.evensteven.phone.model

import java.util.UUID

enum class PathKind { DIRECT, TAILNET, SOCKS_TURN }

/**
 * A named way for a line to reach its server (issues #52/#53, owner decision 2026-12-18).
 *
 * A line is bound to exactly one profile, and the profile fixes signaling and media together:
 * Direct uses the phone's own network, Tailnet the built-in Tailscale for both, and SOCKS+TURN is
 * always relay-only. There is no fallback from one profile to another.
 *
 * One exception, [directAudio]: a line that an older version ran with SOCKS5 but without a required
 * TURN server. It keeps working as it did, and the screens warn that its audio bypasses the path.
 * Only such an old line can create one, and saving the profile with a TURN server ends it.
 */
data class PathProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val kind: PathKind = PathKind.SOCKS_TURN,
    val proxyHost: String = "",
    val proxyPort: Int? = null,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val proxyAuthRequired: Boolean = false,
    val proxyTls: Boolean = false,
    val turnHost: String = "",
    val turnPort: Int? = null,
    val turnUsername: String = "",
    val turnPassword: String = "",
    val turnRealm: String = "",
    val turnTransport: TurnRelayTransport = TurnRelayTransport.TLS,
    /** Signaling uses the SOCKS5 server, call audio does not. See the class comment. */
    val directAudio: Boolean = false,
) {
    val isBuiltIn: Boolean get() = id == DIRECT_ID || id == TAILNET_ID

    /** Every server it needs is named; an empty port means the usual one. Otherwise its lines stay offline. */
    val isComplete: Boolean
        get() = kind != PathKind.SOCKS_TURN ||
            (proxyHost.isNotBlank() && isPort(proxyPort) &&
                (directAudio || (turnHost.isNotBlank() && isPort(turnPort))) &&
                (!proxyAuthRequired || (proxyUsername.isNotBlank() && proxyPassword.isNotBlank())))

    /** [account] bound to this profile. Every path setting is replaced, so none survives from an earlier one. */
    fun applyTo(account: SipAccount): SipAccount {
        val socks = kind == PathKind.SOCKS_TURN
        return account.copy(
            pathProfileId = id,
            useEmbeddedTailscale = kind == PathKind.TAILNET,
            signalingProxyType = if (socks) SignalingProxyType.SOCKS5 else SignalingProxyType.NONE,
            signalingProxyHost = if (socks) proxyHost else "",
            signalingProxyPort = if (socks) proxyPort else null,
            signalingProxyUsername = if (socks) proxyUsername else "",
            signalingProxyPassword = if (socks) proxyPassword else "",
            signalingProxyAuthRequired = socks && proxyAuthRequired,
            signalingProxyTls = socks && proxyTls,
            mediaRelayPolicy = if (socks && !directAudio) MediaRelayPolicy.RELAY_ONLY else MediaRelayPolicy.OFF,
            turnRelayHost = if (socks) turnHost else "",
            turnRelayPort = if (socks) turnPort else null,
            turnRelayUsername = if (socks) turnUsername else "",
            turnRelayPassword = if (socks) turnPassword else "",
            turnRelayRealm = if (socks) turnRealm else "",
            turnRelayTransport = if (socks) turnTransport else TurnRelayTransport.TLS,
        )
    }

    /** Never prints a secret, a user name or a realm. */
    override fun toString(): String =
        "PathProfile(id=$id, name=$name, kind=$kind, proxyHost=$proxyHost, proxyPort=$proxyPort," +
            " proxyTls=$proxyTls, turnHost=$turnHost, turnPort=$turnPort, turnTransport=$turnTransport," +
            " directAudio=$directAudio, credentials=<redacted>)"

    companion object {
        const val DIRECT_ID = "direct"
        const val TAILNET_ID = "tailnet"

        private fun isPort(port: Int?) = port == null || port in 1..65535

        // The screens show translated names for these two.
        val DIRECT = PathProfile(DIRECT_ID, "Direct", PathKind.DIRECT)
        val TAILNET = PathProfile(TAILNET_ID, "Tailscale", PathKind.TAILNET)

        /** The path settings an older version kept in the line itself; id and name are left empty. */
        internal fun settingsOf(a: SipAccount) = PathProfile(
            id = "",
            name = "",
            proxyHost = a.signalingProxyHost.trim(),
            proxyPort = a.signalingProxyPort,
            proxyUsername = a.signalingProxyUsername,
            proxyPassword = a.signalingProxyPassword,
            proxyAuthRequired = a.signalingProxyAuthRequired,
            proxyTls = a.signalingProxyTls,
            turnHost = a.turnRelayHost.trim(),
            turnPort = a.turnRelayPort,
            turnUsername = a.turnRelayUsername,
            turnPassword = a.turnRelayPassword,
            turnRealm = a.turnRelayRealm,
            turnTransport = a.turnRelayTransport,
            directAudio = a.signalingProxyType == SignalingProxyType.SOCKS5 &&
                a.mediaRelayPolicy != MediaRelayPolicy.RELAY_ONLY,
        )
    }
}

/** The saved SOCKS+TURN profiles and which profile each line uses. Pure; storage is the repository's. */
data class PathProfiles(
    val saved: List<PathProfile> = emptyList(),
    val bindings: Map<String, String> = emptyMap(),
) {
    val all: List<PathProfile> get() = listOf(PathProfile.DIRECT, PathProfile.TAILNET) + saved

    fun byId(id: String): PathProfile? = all.firstOrNull { it.id == id }

    fun of(accountId: String): PathProfile? = bindings[accountId]?.let(::byId)

    fun usersOf(profileId: String): Set<String> = bindings.filterValues { it == profileId }.keys

    /** Built-in profiles stay, and so does one that a line still uses: the user rebinds that line first. */
    fun canDelete(profileId: String): Boolean =
        saved.any { it.id == profileId } && usersOf(profileId).isEmpty()

    fun isNameFree(name: String, exceptId: String? = null): Boolean =
        name.isNotBlank() && all.none { it.id != exceptId && it.name.equals(name.trim(), ignoreCase = true) }

    /**
     * Binds [account] and returns it with the settings of its profile. A named profile wins. Without
     * one the line comes from an older version, a backup or a provisioning file, so its own settings
     * choose the profile, and SOCKS+TURN settings nobody saved yet become a new profile. Only fully
     * equal settings share one: merging two different passwords would break a line.
     * A profile id that no longer exists returns null: such a line must never fall back to Direct.
     */
    fun bind(account: SipAccount): Pair<PathProfiles, SipAccount>? {
        if (account.pathProfileId.isNotEmpty()) {
            val chosen = byId(account.pathProfileId) ?: return null
            return copy(bindings = bindings + (account.id to chosen.id)) to chosen.applyTo(account)
        }
        // The engines let SOCKS5 win over built-in Tailscale, and never acted on RELAY_PREFERRED.
        val usesRelay = account.signalingProxyType != SignalingProxyType.NONE ||
            account.mediaRelayPolicy == MediaRelayPolicy.RELAY_ONLY
        val existing = when {
            !usesRelay && account.useEmbeddedTailscale -> PathProfile.TAILNET
            !usesRelay -> PathProfile.DIRECT
            else -> {
                val wanted = PathProfile.settingsOf(account)
                saved.firstOrNull { it.copy(id = "", name = "") == wanted }
            }
        }
        val profile = existing ?: PathProfile.settingsOf(account).let {
            it.copy(id = UUID.randomUUID().toString(), name = freeName(it))
        }
        val next = PathProfiles(
            if (existing == null) saved + profile else saved,
            bindings + (account.id to profile.id),
        )
        return next to profile.applyTo(account)
    }

    private fun freeName(profile: PathProfile): String {
        val kind = if (profile.directAudio) "SOCKS" else "SOCKS + TURN"
        val host = profile.proxyHost.ifEmpty { profile.turnHost }
        val base = if (host.isBlank()) kind else "$kind ($host)"
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { isNameFree(it) }
    }

    companion object {
        /** Another active line with the same SIP address on a different profile, or null. */
        fun conflict(account: SipAccount, others: List<SipAccount>): SipAccount? {
            if (!account.enabled) return null
            return others.firstOrNull {
                it.id != account.id && it.enabled && it.pathProfileId != account.pathProfileId &&
                    it.cleanUser.equals(account.cleanUser, ignoreCase = true) &&
                    it.domain.trim().equals(account.domain.trim(), ignoreCase = true)
            }
        }
    }
}
