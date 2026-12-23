package org.evensteven.phone.ui.seam

/** Pure mirror of the app-side relay config (url/token/cert), carried across the seam. */
data class SeamRelayConfig(val url: String, val token: String, val certSha256: String = "")
