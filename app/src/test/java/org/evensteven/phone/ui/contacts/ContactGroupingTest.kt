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
        // Contact stored "+44 7400 123456" found when user types "07400 123456" (UK),
        // same for Australia (+61/0400) and India (+91/098765).
        val uk = contact("uk", null, "UK", "+44 7400 123456")
        val au = contact("au", null, "AU", "+61 400 000 000")
        val in = contact("in", null, "IN", "+91 98765 43210")
        assertTrue(uk.matchesSearch("07400 123456", ""))
        assertTrue(au.matchesSearch("0400 000 000", ""))
        assertTrue(in.matchesSearch("098765 43210", ""))
        // Without the trunk zero also matches.
        assertTrue(uk.matchesSearch("7400 123456", ""))
    }

    @Test
    fun matchesSearch_shortQuery_doesNotOverMatch() {
        // Two-digit "07" must not become "7" and match any number with a 7.
        val sevens = contact("sevens", null, "Sevens", "777777")
        assertFalse(sevens.matchesSearch("07", ""))
        // "00" must not become "0" and match any number with a 0.
        assertFalse(bobMatches("b-mobile").matchesSearch("00", ""))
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
