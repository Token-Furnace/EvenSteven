package org.evensteven.voicemail.omtp

/** A voicemail text from the carrier: [event] is `STATUS` or `SYNC`. */
data class CarrierText(val event: String, val fields: Map<String, String>) {
    override fun toString() = "CarrierText(event=$event, keys=${fields.keys})"
}

/**
 * Reads `//VVM:EVENT:key=value;key=value` (GSMA TS.46 section 2.8). Returns null for every other
 * text: carriers also send different notices to the same port. A value may contain `=`, so only
 * the first one separates. A line break after a field is a carrier artifact, never part of the
 * value: it is trimmed from every value so `st=R` or a password keeps no newline.
 */
fun parseCarrierText(body: String): CarrierText? {
    val marker = OmtpConstants.DEFAULT_CLIENT_PREFIX + ":"
    if (!body.startsWith(marker)) return null
    val event = body.removePrefix(marker).substringBefore(':', missingDelimiterValue = "")
    if (event.isEmpty()) return null
    val fields = body.removePrefix("$marker$event:").split(';')
        .filter { it.indexOf('=') > 0 }
        .associate { it.substringBefore('=').trim() to it.substringAfter('=').trimEnd('\r', '\n') }
    return CarrierText(event, fields)
}
