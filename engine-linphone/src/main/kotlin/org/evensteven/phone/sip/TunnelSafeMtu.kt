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
 *
 * The value stays well under 1280 rather than equalling it: mediastreamer's
 * reserved overhead is not fully certain (it may size payloads against
 * IPv4+UDP+RTP only, 40 bytes, and append the SRTP tag afterwards), and RTP
 * header extensions or a 16-byte AES-GCM tag can add bytes the simple
 * 1280-minus-headers arithmetic does not budget. At 1240 the worst modelled
 * IPv4 wire size (media 1200 + RTP 12 + extension 12 + GCM tag 16 + IPv4/UDP
 * 28) is 1268 bytes. Inner IPv6 is disabled in the engine
 * (setIpv6Enabled(false)); if it is ever enabled, revisit this value.
 */
internal const val TUNNEL_SAFE_MTU = 1240
