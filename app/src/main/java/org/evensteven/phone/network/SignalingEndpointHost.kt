package org.evensteven.phone.network

/**
 * Pure parser for the host portion of a SIP signaling endpoint.
 *
 * Accepts an optional `sip:`/`sips:` scheme (case-insensitive), optional userinfo
 * terminated by the last `@`, bracketed IPv6 literals with an optional port,
 * unbracketed `host[:port]` values, and strips `;params` / `?headers`.
 * Malformed bracket expressions return `null` rather than a partial host.
 */
object SignalingEndpointHost {

    fun extractHost(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty()) return null

        value = when {
            value.startsWith("sips:", ignoreCase = true) -> value.substring(5)
            value.startsWith("sip:", ignoreCase = true) -> value.substring(4)
            else -> value
        }

        // URI parameters and headers are not part of the host.
        value = value.substringBefore(';').substringBefore('?').trim()
        if (value.isEmpty()) return null

        // Userinfo can contain ':' (and even '@'); the separator is the last '@'.
        val at = value.lastIndexOf('@')
        if (at >= 0) {
            value = value.substring(at + 1).trim()
        }
        if (value.isEmpty()) return null

        if (value.startsWith("[")) {
            val close = value.indexOf(']')
            if (close <= 1) return null
            val remainder = value.substring(close + 1)
            if (remainder.isNotEmpty()) {
                if (!remainder.startsWith(":")) return null
                val port = remainder.substring(1)
                if (port.isEmpty() || !port.all { it.isDigit() }) return null
            }
            return value.substring(1, close)
        }

        // Any stray bracket in an unbracketed host is malformed.
        if (value.any { it == '[' || it == ']' }) return null

        // Unbracketed IPv6 is not a valid SIP host form here; reject instead of
        // truncating at the first colon.
        if (value.count { it == ':' } > 1) return null

        val host = value.substringBefore(':').trim()
        return host.ifEmpty { null }
    }
}
