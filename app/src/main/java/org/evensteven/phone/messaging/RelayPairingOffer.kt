package org.evensteven.phone.messaging

import java.net.URI
import java.net.URLDecoder

/**
 * What the relay's QR code says: where it is, for which number, and a code
 * that works once. The code is not the token, so a photo of it is worthless
 * after pairing.
 */
class RelayPairingOffer internal constructor(val url: String, val number: String, val code: String) {
    val host: String get() = URI(url).host

    /** Never prints the code. */
    override fun toString(): String = "RelayPairingOffer"

    companion object {
        private const val PREFIX = "evensteven-pair:?"

        fun parse(scanned: String): RelayPairingOffer? = runCatching {
            val text = scanned.trim()
            if (!text.startsWith(PREFIX) || text.length > 1000) return null
            val fields = text.removePrefix(PREFIX).split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
            val uri = URI(fields.getValue("u"))
            val number = fields.getValue("d")
            val code = fields.getValue("c")
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            if (!Regex("[2-9][0-9]{9}").matches(number) || !Regex("[A-Za-z0-9_-]{20,100}").matches(code)) return null
            RelayPairingOffer(uri.toString().trimEnd('/'), number, code)
        }.getOrNull()
    }
}
