package org.evensteven.phone.ui.seam

/**
 * Pure mirror of the app-side relay config (url/token/cert), carried across the seam.
 * [isUsable] mirrors the app-side usability check so screens can repeat the
 * service's own relay filter without re-deriving it.
 */
data class SeamRelayConfig(val url: String, val token: String, val certSha256: String = "", val isUsable: Boolean = false)