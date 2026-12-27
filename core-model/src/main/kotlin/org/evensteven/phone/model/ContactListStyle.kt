package org.evensteven.phone.model

/**
 * Display-style home for the #1382 Contacts & recents section. More options
 * (sort, name format, and repeat grouping) will join this same home later;
 * keep display settings extensible here rather than scattering booleans.
 */
enum class ContactListStyle(val storageKey: String) {
    GROUPED_BY_PERSON("grouped_by_person"),
    ONE_PER_NUMBER("one_per_number");

    companion object {
        fun fromStorageKey(key: String?): ContactListStyle =
            entries.firstOrNull { it.storageKey == key } ?: GROUPED_BY_PERSON
    }
}
