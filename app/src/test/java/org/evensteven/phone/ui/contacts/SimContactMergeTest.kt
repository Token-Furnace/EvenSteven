package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.DeviceContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1381 SIM-listing slice: pins the pure merge seam [mergeSimContacts] —
 * saved contacts win, SIM rows append standalone, no duplicate row per
 * number. Made-up numbers only (+1-555-010x family).
 */
class SimContactMergeTest {

    private fun saved(
        id: String = "saved-1",
        name: String = "Saved Contact",
        number: String = "+1 555-0101"
    ): DeviceContact = DeviceContact(
        id = id,
        name = name,
        number = number,
        contactId = null
    )

    private fun sim(
        id: String,
        name: String,
        number: String,
        contactId: Long? = null
    ): DeviceContact = DeviceContact(
        id = id,
        name = name,
        number = number,
        contactId = contactId
    )

    @Test
    fun simEntryWithSavedNumber_dropped_savedRowUnchanged() {
        val existing = listOf(saved())
        // Same digits through different formatting: the saved contact wins.
        val simEntries = listOf(
            sim(id = "sim:0:15550101", name = "SIM Duplicate", number = "+1-555-0101")
        )
        val result = mergeSimContacts(existing, simEntries)
        assertEquals(1, result.size)
        assertEquals("Saved Contact", result[0].name)
        assertEquals("saved-1", result[0].id)
        assertEquals("+1 555-0101", result[0].number)
    }

    @Test
    fun uniqueSimEntry_appendedStandalone_contactIdNull() {
        val existing = listOf(saved())
        val simEntries = listOf(
            sim(id = "sim:0:15550102", name = "SIM One", number = "+1-555-0102")
        )
        val result = mergeSimContacts(existing, simEntries)
        assertEquals(2, result.size)
        assertEquals("Saved Contact", result[0].name)
        val appended = result[1]
        assertEquals("SIM One", appended.name)
        assertEquals("+1-555-0102", appended.number)
        assertNull(appended.contactId)
        assertNotEquals("saved-1", appended.id)
    }

    @Test
    fun twoSims_differentNumbers_bothListed() {
        val existing = listOf(saved())
        val simEntries = listOf(
            sim(id = "sim:0:15550111", name = "Carrier One", number = "+1-555-0111"),
            sim(id = "sim:1:15550112", name = "Carrier Two", number = "+1-555-0112")
        )
        val result = mergeSimContacts(existing, simEntries)
        assertEquals(3, result.size)
        assertEquals("Saved Contact", result[0].name)
        assertEquals("Carrier One", result[1].name)
        assertEquals("Carrier Two", result[2].name)
        assertTrue(result.any { it.id == "sim:0:15550111" })
        assertTrue(result.any { it.id == "sim:1:15550112" })
    }

    @Test
    fun emptySimList_existingUnchanged() {
        val existing = listOf(saved(), saved(id = "saved-2", name = "Second", number = "+1 555-0104"))
        val result = mergeSimContacts(existing, emptyList())
        assertEquals(existing.size, result.size)
        assertEquals(existing[0].name, result[0].name)
        assertEquals(existing[1].name, result[1].name)
        assertEquals(existing.map { it.id }, result.map { it.id })
    }

    @Test
    fun blankNameShowsNumber_blankNumberDropped() {
        val existing = listOf(saved())
        val simEntries = listOf(
            sim(id = "sim:0:15550103", name = "", number = "+1-555-0103"),
            sim(id = "sim:0:blank", name = "Blank Number", number = "")
        )
        val result = mergeSimContacts(existing, simEntries)
        assertEquals(2, result.size)
        val blankNameRow = result[1]
        assertEquals("+1-555-0103", blankNameRow.name)
        assertEquals("+1-555-0103", blankNameRow.number)
        assertTrue(result.none { it.name == "Blank Number" })
    }

    @Test
    fun sameNumberDifferentNames_bothSubsSurvive() {
        val existing = listOf(saved())
        val simEntries = listOf(
            sim(id = "sim:0:15550111", name = "Carrier One", number = "+1-555-0111"),
            sim(id = "sim:1:15550111", name = "Carrier Two", number = "+1-555-0111")
        )
        val result = mergeSimContacts(existing, simEntries)
        assertEquals(3, result.size)
        assertEquals("Carrier One", result[1].name)
        assertEquals("Carrier Two", result[2].name)
    }

    @Test
    fun exactDuplicateSimEntries_collapseToOne() {
        val existing = listOf(saved())
        val simEntries = listOf(
            sim(id = "sim:0:a", name = "Carrier One", number = "+1-555-0111"),
            sim(id = "sim:0:b", name = "Carrier One", number = "+1-555-0111")
        )
        val result = mergeSimContacts(existing, simEntries)
        assertEquals(2, result.size)
        assertEquals(1, result.count { it.number == "+1-555-0111" })
    }
}
