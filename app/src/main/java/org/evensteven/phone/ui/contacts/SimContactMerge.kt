package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.DeviceContact

/**
 * #1381 SIM-listing slice: pure merge seam between saved device contacts and
 * best-effort SIM ICC ADN / SIM-account entries.
 *
 * The saved contact list wins: existing rows come first, unchanged in order
 * and content, and a SIM entry whose normalized number already belongs to a
 * saved contact is dropped so one number never produces two rows. SIM rows
 * are appended standalone with their own synthetic id and a null contact id;
 * contactId is never read, rewritten or used to merge here.
 */
fun mergeSimContacts(
    existing: List<DeviceContact>,
    simEntries: List<DeviceContact>
): List<DeviceContact> {
    val savedDigits = existing.mapTo(HashSet<String>()) { it.digitsOnly }
    val result = ArrayList<DeviceContact>(existing.size + simEntries.size)
    result.addAll(existing)

    val seen = HashSet<String>()
    for (entry in simEntries) {
        val digits = entry.digitsOnly
        // Blank number (or a number with no digits) never becomes a row.
        if (digits.isBlank()) continue
        // Saved contact wins: no duplicate row for the same number.
        if (savedDigits.contains(digits)) continue
        // A blank name is displayed as the entry's own number so the row stays readable.
        val displayName = if (entry.name.isBlank()) entry.number else entry.name
        // Dedupe among SIM entries: same number under different names survives,
        // exact duplicates (same digits, same trimmed/lowercased name) collapse.
        val key = digits + '\u001f' + displayName.trim().lowercase()
        if (!seen.add(key)) continue
        val row = if (displayName == entry.name) {
            entry
        } else {
            entry.copy(name = displayName, t9Name = DeviceContact.toT9Key(displayName))
        }
        result.add(row)
    }
    return result
}

/**
 * Deterministic synthetic id for one SIM entry: the same subscription, row and
 * number always map to the same id. A null [rowId] falls back to the
 * digits-only form of [number] so rows without a provider row id stay stable.
 */
fun simContactId(subscriptionId: Int, rowId: Long?, number: String): String {
    val suffix = rowId?.toString() ?: DeviceContact.numberIndex(number)
    return "sim:$subscriptionId:$suffix"
}
