package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.model.DeviceContact

data class GroupedContact(
    val contactId: Long?,
    val name: String,
    val numbers: List<DeviceContact>,
    val emails: List<String>,
    val photoUri: String?,
    /** Per-row key override: ONE_PER_NUMBER rows of one person share contactId but must not share a LazyColumn key. */
    val rowKey: String? = null
) {
    val id: String
        get() = rowKey ?: contactId?.let { "contact:$it" } ?: numbers.firstOrNull()?.id ?: "contact:?"

    val defaultNumber: DeviceContact?
        get() = numbers.firstOrNull { it.isDefaultNumber } ?: numbers.firstOrNull()

    /** Blank/blank searches match all groups; otherwise any number, name, or email may match. */
    fun matchesSearch(queryDigits: String, queryText: String): Boolean {
        if (queryDigits.isBlank() && queryText.isBlank()) return true
        val query = DeviceContact.nationalDigits(queryDigits)
        return (query.isNotBlank() && numbers.any { contact ->
            // Match the typed (trunk-normalized) digits against BOTH:
            //   a) the contact's trunk-normalized digits
            //   b) the contact's literal digits (stored "07123456" typed "07").
            // Unidirectional: contact contains query. The reverse is NOT checked
            // (would over-match bob, whose digits are a substring of a longer query).
            DeviceContact.nationalDigits(contact.digitsOnly).contains(query)
                || contact.digitsOnly.contains(query)
        }) ||
            (queryText.isNotBlank() && (
                name.contains(queryText, ignoreCase = true) ||
                    emails.any { it.contains(queryText, ignoreCase = true) }
                ))
    }
}

/**
 * Groups by contact ID in first-seen order. Null-ID entries each stay separate.
 * Entries with blank numbers are skipped; blank names are permitted and the
 * first non-blank name/photo in a group is used.
 */
fun groupContactsByPerson(
    entries: List<DeviceContact>,
    emailsByContactId: Map<Long, List<String>> = emptyMap()
): List<GroupedContact> {
    data class Bucket(val contactId: Long?, val firstEntry: DeviceContact, val numbers: MutableList<DeviceContact>)

    val ordered = mutableListOf<Bucket>()
    val byContactId = linkedMapOf<Long, Bucket>()
    for (entry in entries) {
        if (entry.number.isBlank()) continue
        // #1382 explorer pin: only a positive contact id groups; 0/null ids are
        // standalone rows (0L from the provider never merges persons).
        val cid = entry.contactId?.takeIf { it > 0 }
        val bucket = if (cid == null) {
            Bucket(null, entry, mutableListOf()).also(ordered::add)
        } else {
            byContactId.getOrPut(cid) {
                Bucket(cid, entry, mutableListOf()).also(ordered::add)
            }
        }
        val key = runCatching { DeviceContact.numberIndex(entry.number) }.getOrDefault(entry.digitsOnly)
        val duplicateIndex = bucket.numbers.indexOfFirst {
            runCatching { DeviceContact.numberIndex(it.number) }.getOrDefault(it.digitsOnly) == key
        }
        if (duplicateIndex < 0) {
            bucket.numbers.add(entry)
        } else {
            val existing = bucket.numbers[duplicateIndex]
            val preferIncoming = (entry.isDefaultNumber && !existing.isDefaultNumber) ||
                (entry.numberTypeLabel != null && existing.numberTypeLabel == null)
            val preferred = if (preferIncoming) entry else existing
            bucket.numbers[duplicateIndex] = preferred.copy(
                isDefaultNumber = existing.isDefaultNumber || entry.isDefaultNumber,
                numberTypeLabel = preferred.numberTypeLabel ?: (if (preferIncoming) existing.numberTypeLabel else entry.numberTypeLabel)
            )
        }
    }

    return ordered.map { bucket ->
        val emails = bucket.contactId?.let { emailsByContactId[it] }.orEmpty()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinctBy { it.lowercase() }
        GroupedContact(
            contactId = bucket.contactId,
            name = bucket.firstEntry.name.takeIf(String::isNotBlank)
                ?: bucket.numbers.firstNotNullOfOrNull { it.name.takeIf(String::isNotBlank) }.orEmpty(),
            numbers = bucket.numbers.withIndex()
                .sortedWith(compareByDescending<IndexedValue<DeviceContact>> { it.value.isDefaultNumber }.thenBy { it.index })
                .map { it.value },
            emails = emails,
            photoUri = bucket.firstEntry.photoUri?.takeIf(String::isNotBlank)
                ?: bucket.numbers.firstNotNullOfOrNull { it.photoUri?.takeIf(String::isNotBlank) }
        )
    }
}

/** Applies the requested row style while retaining the same grouped-contact model. */
fun groupContactsForStyle(
    entries: List<DeviceContact>,
    style: ContactListStyle,
    emailsByContactId: Map<Long, List<String>> = emptyMap()
): List<GroupedContact> = when (style) {
    ContactListStyle.GROUPED_BY_PERSON -> groupContactsByPerson(entries, emailsByContactId)
    ContactListStyle.ONE_PER_NUMBER -> entries.asSequence()
        .filter { it.number.isNotBlank() }
        .map { entry ->
            GroupedContact(
                contactId = entry.contactId,
                name = entry.name,
                numbers = listOf(entry),
                emails = entry.contactId?.let { emailsByContactId[it] }.orEmpty()
                    .map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() },
                photoUri = entry.photoUri,
                rowKey = "number:${entry.id}"
            )
        }
        .toList()
}
