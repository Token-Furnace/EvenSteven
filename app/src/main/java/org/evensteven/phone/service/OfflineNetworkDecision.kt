package org.evensteven.phone.service

internal data class OfflineNetworkCheck(
    val vpn: Boolean,
    val internet: Boolean,
    val validated: Boolean,
)

internal fun hasNonVpnInternetNetwork(networks: Iterable<OfflineNetworkCheck>): Boolean =
    networks.any { it.internet && !it.vpn }
