package org.evensteven.phone.i18n

import org.evensteven.phone.model.DeviceContact
import org.junit.Assert.*
import org.junit.Test

class ContactIndexTest {
    @Test fun indexesDecimalScriptsWithoutChangingAddress() {
        val raw = "+١٢ ۳۴-５６𝟟"
        val contact = DeviceContact("1", "Taylor", raw)
        assertEquals(raw, contact.number)
        assertEquals("1234567", contact.digitsOnly)
        assertEquals("1234567", DeviceContact.searchDigits("+۱۲٣４５６𝟟#", dialpadOnly = true))
        assertEquals("", DeviceContact.searchDigits("alice12@example.org", dialpadOnly = true))
    }

    @Test fun equivalentNamesHaveEquivalentKeys() {
        assertEquals("685537", DeviceContact.toT9Key("Müller"))
        assertEquals("685537", DeviceContact.toT9Key("Mu\u0308ller"))
        assertEquals("2539829567", DeviceContact.toT9Key("Alex Taylor"))
        assertEquals("4225", DeviceContact.toT9Key("Иван"))
        assertFalse(DeviceContact.toT9Key("A李B").contains("22"))
    }
}
