package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.ContactListStyle
import org.evensteven.phone.model.DeviceContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactGroupingTest {
    private fun contact(
        id: String,
        contactId: Long?,
        name: String,
        number: String,
        type: String? = null,
        default: Boolean = false
    ) = DeviceContact(
        id = id,
        contactId = contactId,
        name = name,
        number = number,
        numberTypeLabel = type,
        isDefaultNumber = default
    )

    private val entries = listOf(
        contact("a-home", 1, "Alice", "+1-555-0101", "Home"),
        contact("b-mobile", 2, "Bob", "+1-555-0103", "Mobile", true),
        contact("a-mobile", 1, "Alice", "+1-555-0102", "Mobile", true),
        contact("b-home", 2, "Bob", "+1-555-0104", "Home")
    )

    @Test
    fun groupsPersons_preservingNumbersTypesAndDefaultFirst() {
        val groups = groupContactsByPerson(entries)
        assertEquals(2, groups.size)
        assertEquals(listOf("+1-555-0102", "+1-555-0101"), groups[0].numbers.map { it.number })
        assertEquals(listOf("Mobile", "Home"), groups[0].numbers.map { it.numberTypeLabel })
        assertEquals("+1-555-0102", groups[0].defaultNumber?.number)
        assertEquals(listOf("+1-555-0103", "+1-555-0104"), groups[1].numbers.map { it.number })
    }

    @Test
    fun onePerNumber_producesOneRowForEachNumber() {
        val rows = groupContactsForStyle(entries, ContactListStyle.ONE_PER_NUMBER)
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.numbers.size == 1 })
        assertEquals(4, rows.map { it.id }.toSet().size)
    }

    @Test
    fun emailsAreTrimmedDeduplicatedAndSearchableWithAnyNumber() {
        val groups = groupContactsByPerson(
            entries,
            mapOf(1L to listOf(" alice@example.test ", "ALICE@example.test", "work@example.test"))
        )
        val alice = groups.first()
        assertEquals(listOf("alice@example.test", "work@example.test"), alice.emails)
        assertTrue(alice.matchesSearch("5550101", ""))
        assertTrue(alice.matchesSearch("", "WORK@EXAMPLE"))
        assertTrue(alice.matchesSearch("", ""))
        assertFalse(alice.matchesSearch("5559999", "nobody"))
    }

    @Test
    fun matchesSearch_internationalStoredMatchesNationalTyped() {
        // Contact stored "+44 7400 123456" found when user types "07400123456" (UK),
        // same for Australia (+61/0400) and India (+91/098765). Group real rows first,
        // then match on the group (matchesSearch lives on GroupedContact).
        val uk = contact("uk", null, "UK", "+44 7400 123456")
        val au = contact("au", null, "AU", "+61 400 000 000")
        val india = contact("in", null, "IN", "+91 98765 43210")
        val groups = groupContactsByPerson(listOf(uk, au, india))
        assertTrue(groups.first { it.numbers.any { it.number == "+44 7400 123456" } }
            .matchesSearch("07400123456", ""))
        assertTrue(groups.first { it.numbers.any { it.number == "+61 400 000 000" } }
            .matchesSearch("0400000000", ""))
        assertTrue(groups.first { it.numbers.any { it.number == "+91 98765 43210" } }
            .matchesSearch("09876543210", ""))
        // Without the trunk zero also matches.
        assertTrue(groups.first { it.numbers.any { it.number == "+44 7400 123456" } }
            .matchesSearch("7400123456", ""))
    }

    @Test
    fun matchesSearch_storedTrunkZeroMatchesShortTypedQuery() {
        // Stored "07123456" found when user types "07": literal fallback
        // contact.digitsOnly.contains(query) catches normalization stripping the
        // stored leading zero while keeping the query's.
        val stored = contact("stored", null, "Stored", "07123456")
        val groups = groupContactsByPerson(listOf(stored))
        assertTrue(groups.first().matchesSearch("07", ""))
    }

    @Test
    fun matchesSearch_shortQuery_doesNotOverMatch() {
        // Two-digit "07" must not become "7" and match any number with a 7.
        val sevens = contact("sevens", null, "Sevens", "777777")
        val groups = groupContactsByPerson(listOf(sevens))
        assertFalse(groups.first().matchesSearch("07", ""))
        // "00" must not become "0" and match any number with a 0.
        assertFalse(groupContactsByPerson(listOf(bobMatches("b-mobile"))).first()
            .matchesSearch("00", ""))
    }

    private fun bobMatches(id: String) = contact(id, 2L, "Bob", "+1-555-0103")

    @Test
    fun nullContactIdsNeverMergeOrDrop() {
        val rows = listOf(
            contact("unlinked-1", null, "", "+1-555-0105"),
            contact("unlinked-2", null, "", "+1-555-0106")
        )
        val groups = groupContactsByPerson(rows)
        assertEquals(2, groups.size)
        assertEquals(listOf("unlinked-1", "unlinked-2"), groups.map { it.id })
    }

    @Test
    fun listStyleStorageKeyDefaultsSafely() {
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, ContactListStyle.fromStorageKey(null))
        assertEquals(ContactListStyle.GROUPED_BY_PERSON, ContactListStyle.fromStorageKey("unknown"))
        assertEquals(ContactListStyle.ONE_PER_NUMBER, ContactListStyle.fromStorageKey("one_per_number"))
    }

    @Test
    fun duplicateNumbersAreDeduplicatedAndRicherEntryWins() {
        val groups = groupContactsByPerson(listOf(
            contact("first", 9, "Sam", "+1-555-0107"),
            contact("richer", 9, "Sam", "+1-555-0107", "Work", true)
        ))
        assertEquals(1, groups.single().numbers.size)
        assertEquals("richer", groups.single().numbers.single().id)
        assertEquals("Work", groups.single().numbers.single().numberTypeLabel)
        assertTrue(groups.single().numbers.single().isDefaultNumber)
    }
}
