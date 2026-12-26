package org.evensteven.phone.model

/**
 * Cellular caller-name precedence: conference > contact > built-in > CNAP > number > fallback.
 * CNAP is trimmed (the former primary-call policy); a non-blank contact or number
 * is returned untrimmed, and a blank contact falls through, matching both former
 * inline merges. A non-null [conference] label wins; the fallback tier is UNKNOWN.
 */
fun resolveCallerName(
    conference: String?,
    contact: String?,
    network: String?,
    number: String,
    fallback: String,
    builtIn: String? = null,
): Pair<String, CallerNameSource> {
    if (conference != null) return conference to CallerNameSource.CONFERENCE
    val resolvedContact = contact?.takeIf { it.isNotBlank() }
    if (resolvedContact != null) return resolvedContact to CallerNameSource.CONTACT
    val resolvedBuiltIn = builtIn?.takeIf { it.isNotBlank() }
    if (resolvedBuiltIn != null) return resolvedBuiltIn to CallerNameSource.BUILT_IN
    val trimmedNetwork = network?.trim().orEmpty()
    if (trimmedNetwork.isNotBlank()) return trimmedNetwork to CallerNameSource.NETWORK
    if (number.isNotBlank()) return number to CallerNameSource.NUMBER
    return fallback to CallerNameSource.UNKNOWN
}
