package org.evensteven.phone.sip

/**
 * The largest IP packet Linphone may build for a call.
 *
 * Tailscale carries at most 1280 bytes, the smallest link size that every IPv6
 * network must support. RFC 8200 section 5: "IPv6 requires that every link in
 * the Internet have an MTU of 1280 octets or greater."
 *
 * Without this limit full video packets were 1262 bytes, 1290 with the IPv4
 * and UDP headers, so they had to be split in the tunnel. On the Galaxy S20
 * packets of that size stopped arriving after one to three minutes of video,
 * while smaller ones kept coming.
 */
internal const val TUNNEL_SAFE_MTU = 1280
