package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord

/**
 * Normalizes a phone number or SIP URI for favorite deduplication and contact name lookup.
 */
fun canonicalFavoriteNumber(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val lower = trimmed.lowercase()
    if (lower.startsWith("sip:") || lower.startsWith("sips:") || lower.contains('@')) {
        return lower.removePrefix("sip:").removePrefix("sips:").trim()
    }
    val digits = trimmed.filter { it in '0'..'9' }
    return if (digits.isNotEmpty()) digits else lower
}

/**
 * Key used to store and join personal caller labels.
 *
 * Decision: this deliberately reuses [canonicalFavoriteNumber] instead
 * of adding a transport prefix. Favorites already key phone numbers by
 * bare digits and SIP addresses by the bare lowercased address (the
 * '@' stays), and no existing favorite key carries a transport prefix.
 * One key space means a label set from a favorite or contact surface
 * matches the same call rows.
 *
 * Known trade-off: CallIdentityMatcher distinguishes a SIP identity
 * from a cellular number, while this key can collide for a bare SIP
 * extension ("200") and the cellular number "200". That collision
 * already exists in favorites deduplication; labels are presentation
 * only and must never drive identity or authorization decisions.
 */
fun callerLabelKey(raw: String): String = canonicalFavoriteNumber(raw)

/**
 * Attaches the user's own label without touching [UnifiedCallRecord.remoteName]
 * or [UnifiedCallRecord.nameSource]: a personal label annotates a row, it
 * never becomes the row's name or provenance.
 *
 * Eligibility is an eligible visible number
 * ([SystemCallLogMapper.isEligibleLabelNumber]): system rows already
 * have withheld/sentinel numbers blanked by the mapper's
 * presentation-aware projection, and the sentinel check here keeps
 * any other producer's withheld rows out of the label join too.
 */
fun applyPersonalLabel(
    record: UnifiedCallRecord,
    callerLabels: Map<String, String>
): UnifiedCallRecord {
    if (callerLabels.isEmpty() ||
        !SystemCallLogMapper.isEligibleLabelNumber(record.remoteNumber)
    ) return record
    val label = callerLabels[callerLabelKey(record.remoteNumber)]
    return if (!label.isNullOrBlank()) record.copy(personalLabel = label) else record
}

/**
 * Contact-name upgrade for a history row (issue #37 step 1).
 *
 * A non-blank contact hit always upgrades the source to CONTACT, even
 * when the contact name equals the cached/stored name: the name string
 * is unchanged in that case, but the provenance is now verified
 * against the user's contacts instead of merely system-cached.
 */
fun applyContactName(
    record: UnifiedCallRecord,
    contactLookup: Map<String, String>
): UnifiedCallRecord {
    if (contactLookup.isEmpty() || record.remoteNumber.isBlank()) return record
    val exactKey = canonicalFavoriteNumber(record.remoteNumber)
    val digits = record.remoteNumber.filter { it in '0'..'9' }
    val resolved = contactLookup[exactKey]
        ?: if (digits.length >= 7) contactLookup["s:${digits.takeLast(9)}"] else null
    return if (!resolved.isNullOrBlank()) {
        record.copy(remoteName = resolved, nameSource = CallerNameSource.CONTACT)
    } else {
        record
    }
}

fun cellularCallDirection(type: Int): CallDirection =
    SystemCallLogMapper.directionFor(type)
