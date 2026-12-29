package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.screening.CountryPhoneReader
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord

/**
 * Normalizes a phone number or SIP URI for favorite deduplication and contact name lookup.
 */
fun canonicalFavoriteNumber(raw: String, regionIso: String? = null): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val lower = trimmed.lowercase()
    if (lower.startsWith("sip:") || lower.startsWith("sips:") || lower.contains('@')) {
        return lower.removePrefix("sip:").removePrefix("sips:").trim()
    }
    if (regionIso != null) {
        val read = CountryPhoneReader.internationalDigits(trimmed, regionIso)
        if (read != null) return read
        // Keep an unattributed national address out of the international key space.
        val local = CountryPhoneReader.phoneText(trimmed) ?: return lower
        if (local.length >= 7) return "local:$local"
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
    val label = personalLabelFor(record.remoteNumber, callerLabels)
    return if (label != null) record.copy(personalLabel = label) else record
}

/** The user's own label for [number], or null; a hidden number never has one. */
fun personalLabelFor(number: String, callerLabels: Map<String, String>): String? {
    if (callerLabels.isEmpty() || !SystemCallLogMapper.isEligibleLabelNumber(number)) return null
    return callerLabels[callerLabelKey(number)]?.takeIf { it.isNotBlank() }
}

// Favorites and personal labels have persisted keys. Contact lookup instead
// requires a complete phone address or a SIP identity including its host.
private fun contactKey(address: String, regionIso: String?): String? {
    if ('@' !in address && CountryPhoneReader.phoneText(address) == null) return null
    return canonicalFavoriteNumber(address, regionIso)
}

/** An unscoped contact may have a different international reading on each SIM. */
fun ambiguousContact(number: String, regions: Set<String?>): Boolean {
    if (regions.size < 2 || number.trimStart().startsWith("+")) return false
    return regions.mapNotNull { iso -> iso?.let { CountryPhoneReader.internationalDigits(number, it) } }
        .distinct().size > 1
}

/**
 * Contact-name join for a history row (issue #37 step 1; deletion
 * contract corrected per #517 review HOLD).
 *
 * A non-blank contact hit always upgrades the source to CONTACT, even
 * when the contact name equals the cached/stored name: the name string
 * is unchanged in that case, but the provenance is now verified
 * against the user's contacts instead of merely system-cached.
 *
 * An empty lookup means no judgment is possible (permission not
 * granted): the record is returned unchanged, stored provenance kept.
 *
 * A non-empty lookup that misses means the contact no longer resolves
 * (deleted): a row whose stored name claims CONTACT provenance is
 * downgraded truthfully to the presented number with NUMBER source —
 * the same fallback the live-call resolver applies — instead of
 * presenting a stale deleted-contact name as contact-verified.
 * Non-CONTACT rows (system-cached CNAP etc.) are untouched on miss:
 * their name did not come from contacts, so contacts say nothing
 * about it.
 */
fun applyContactName(
    record: UnifiedCallRecord,
    contactLookup: Map<String, String>,
    regionIso: String? = null
): UnifiedCallRecord {
    if (contactLookup.isEmpty() || !SystemCallLogMapper.isEligibleLabelNumber(record.remoteNumber)) return record
    val resolved = contactKey(record.remoteNumber, regionIso)?.let(contactLookup::get)
    return when {
        !resolved.isNullOrBlank() ->
            record.copy(remoteName = resolved, nameSource = CallerNameSource.CONTACT)
        record.nameSource == CallerNameSource.CONTACT ->
            record.copy(
                remoteName = record.remoteNumber,
                nameSource = CallerNameSource.NUMBER,
            )
        else -> record
    }
}

/**
 * #1489: once contacts have answered and none matched, a SIP row is titled by
 * its address, never by the name the far end sent (RFC 3261 section 20.20,
 * From display-name, is chosen by the sender). That name stays in
 * [UnifiedCallRecord.sentName] to be drawn with a label. Run after
 * [applyContactName]; publication only, the stored row is not touched.
 */
fun applySentNameRule(record: UnifiedCallRecord): UnifiedCallRecord =
    if (record.transportType != CallTransportType.SIP ||
        record.nameSource == CallerNameSource.CONTACT ||
        record.nameSource == CallerNameSource.CONFERENCE ||
        record.remoteNumber.isBlank() && record.sentName == null
    ) record
    else record.copy(remoteName = record.remoteNumber, nameSource = CallerNameSource.NUMBER)

/** A built-in caller-name rule is scoped to one line and one canonical number. */
data class BuiltInNumberNameKey(val lineId: CallLineId?, val number: String)

fun builtInNumberNameKey(lineId: CallLineId?, number: String): BuiltInNumberNameKey =
    BuiltInNumberNameKey(lineId, canonicalFavoriteNumber(number))

/** Applies caller-supplied built-in wording without overriding a saved contact. */
fun applyBuiltInName(
    record: UnifiedCallRecord,
    lookup: Map<BuiltInNumberNameKey, String>,
): UnifiedCallRecord {
    if (record.nameSource != CallerNameSource.NUMBER ||
        record.transportType != CallTransportType.CELLULAR ||
        !SystemCallLogMapper.isEligibleLabelNumber(record.remoteNumber)
    ) return record
    val exactKey = builtInNumberNameKey(record.lineId, record.remoteNumber)
    val name = (lookup[exactKey]
        ?: if (record.lineId != null) lookup[exactKey.copy(lineId = null)] else null)
        ?.takeIf { it.isNotBlank() }
        ?: return record
    return record.copy(remoteName = name, nameSource = CallerNameSource.BUILT_IN)
}

/**
 * Builds the contact-name lookup from provider rows (issue #37;
 * extracted from the app builder so the join policy is testable
 * against the real production loop, #517 review HOLD).
 *
 * First hit wins per key (`putIfAbsent`): duplicate provider rows
 * for one canonical number resolve deterministically to the first
 * name seen. Blank numbers/names are skipped. Never store suffix aliases:
 * two different people can share the last nine digits even within a country.
 */
fun buildContactNameLookup(
    rows: Sequence<Pair<String, String>>,
    regionIso: String? = null
): Map<String, String> {
    val map = HashMap<String, String>()
    for ((rawNumber, rawName) in rows) {
        val number = rawNumber.trim()
        val name = rawName.trim()
        if (number.isBlank() || name.isBlank()) continue
        val key = contactKey(number, regionIso) ?: continue
        map.putIfAbsent(key, name)
    }
    return map
}

/** Resolve ambiguous contacts once per inventory, before indexing by line. */
fun contactNamesByRegion(
    rows: List<Pair<String, String>>,
    regions: Set<String?>,
): Map<String?, Map<String, String>> {
    val eligible = if (regions.count { it != null } < 2) rows
        else rows.filterNot { (number, _) -> ambiguousContact(number, regions) }
    return regions.associateWith { buildContactNameLookup(eligible.asSequence(), it) }
}

fun cellularCallDirection(type: Int): CallDirection =
    SystemCallLogMapper.directionFor(type)
