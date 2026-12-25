package org.evensteven.phone.ui.seam

/** Pure mirror of the Web Push subscription key material (raw key bytes). */
data class SeamWebPushKeys(
    val privateKeyPkcs8: ByteArray,
    val publicKey: ByteArray,
    val authSecret: ByteArray,
)
