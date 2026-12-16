package org.evensteven.phone.i18n

import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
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

    private fun recent(name: String, number: String, lineLabel: String = "Mobile") = UnifiedCallRecord(
        uniqueKey = "r:$number",
        localDbId = 1L,
        systemCallLogId = null,
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = lineLabel,
        remoteNumber = number,
        remoteName = name,
        direction = CallDirection.INCOMING,
        timestampMs = 0L,
        durationSec = 0L
    )

    @Test fun formattedNumberQueryMatchesConsistentlyAcrossLists_preservesDialTarget() {
        val target = "+1 (555) 123-4567"
        val contact = DeviceContact("1", "Alice", target)
        val favorite = FavoriteContact(id = 1L, name = "Alice", number = target)
        val rec = recent("Alice", target)

        val q = TelephoneSearch.parseQuery("555 123 4567")
        assertEquals(TelephoneSearch.QueryKind.TELEPHONE, q.kind)
        assertTrue("contact", TelephoneSearch.matchesContact(contact, q))
        assertTrue("favorite", TelephoneSearch.matchesFavorite(favorite, q))
        assertTrue("recent", TelephoneSearch.matchesRecent(rec, q))

        // Original dial targets preserved (never rewritten).
        assertEquals(target, contact.number)
        assertEquals(target, favorite.number)
        assertEquals(target, rec.remoteNumber)
    }

    @Test fun punctuationMixedDecimalScriptsAndMixedTextAreNormalizedOnlyForQuery() {
        val contact = DeviceContact("2", "Bob", "+١٢ ۳۴-５６𝟟")
        val fav = FavoriteContact(id = 2L, name = "Bob", number = "+١٢ ۳۴-５۶𝟟")
        val rec = recent("Bob", "+١٢ ۳۴-５６𝟟")
        val q = TelephoneSearch.parseQuery("+12-34 56")
        assertTrue(TelephoneSearch.matchesContact(contact, q))
        assertTrue(TelephoneSearch.matchesFavorite(fav, q))
        assertTrue(TelephoneSearch.matchesRecent(rec, q))
        // Mixed text name with digits must not trigger numeric telephone match.
        val literal = TelephoneSearch.parseQuery("Room 12")
        assertEquals(TelephoneSearch.QueryKind.LITERAL, literal.kind)
        val room = DeviceContact("3", "Room 12", "+9990001111")
        assertFalse("mixed text is not a telephone query", TelephoneSearch.matchesContact(room, TelephoneSearch.parseQuery("12")))
        assertTrue("literal name search still works", TelephoneSearch.matchesContact(room, literal))
    }

    @Test fun numericSipUserAndLiteralSipAddressPreserved() {
        val sipContact = DeviceContact("4", "PBX", "12345@example.org")
        val sipFav = FavoriteContact(id = 4L, name = "PBX", number = "12345@example.org")
        val sipRec = recent("PBX", "12345@example.org")
        val numericQuery = TelephoneSearch.parseQuery("12345")
        assertTrue(TelephoneSearch.matchesContact(sipContact, numericQuery))
        assertTrue(TelephoneSearch.matchesFavorite(sipFav, numericQuery))
        assertTrue(TelephoneSearch.matchesRecent(sipRec, numericQuery))
        // Literal SIP address search remains literal.
        val sipLiteral = TelephoneSearch.parseQuery("alice@example.org")
        assertEquals(TelephoneSearch.QueryKind.LITERAL, sipLiteral.kind)
        assertTrue(TelephoneSearch.matchesContact(DeviceContact("5", "Alice", "sip:alice@example.org"), sipLiteral))
        // Dial target never rewritten.
        assertEquals("12345@example.org", sipContact.number)
    }

    @Test fun shortPartialAndDifferentIdentityDigitsDoNotFalseMatch() {
        val a = DeviceContact("10", "Alice", "+15551230000")
        val b = DeviceContact("11", "Bob", "+15551239999")
        val shortQuery = TelephoneSearch.parseQuery("12")
        // Short/partial query should not match unrelated longer numbers indiscriminately?
        // It is a telephone query; matching is by normalized digit containment - but
        // identities with same short fragment must be distinguished by actual full number.
        // "12" appears in both; but a query that is a short partial of a different identity
        // must not match a contact whose number doesn't contain it.
        val c = DeviceContact("12", "Carol", "+15559870000")
        assertFalse(TelephoneSearch.matchesContact(c, shortQuery))
        // Identical digits belonging to different identities: only the one with that number matches.
        val exactA = TelephoneSearch.parseQuery("+1 555 123 0000")
        assertTrue(TelephoneSearch.matchesContact(a, exactA))
        assertFalse(TelephoneSearch.matchesContact(b, exactA))
        // raw identity preserved
        assertEquals("+15551230000", a.number)
        assertEquals("+15551239999", b.number)
    }

    @Test fun t9OnlyForEligibleNumericQueries() {
        val contact = DeviceContact("20", "Müller", "+100000")
        val t9 = TelephoneSearch.parseQuery("685537")
        assertEquals(TelephoneSearch.QueryKind.TELEPHONE, t9.kind)
        assertTrue(TelephoneSearch.matchesContactT9(contact, t9))
        // Literal query with letters must not use T9.
        val literal = TelephoneSearch.parseQuery("Muller")
        assertEquals(TelephoneSearch.QueryKind.LITERAL, literal.kind)
        assertFalse(TelephoneSearch.matchesContactT9(contact, literal))
        // Existing dialpad behavior preserved.
        assertEquals("685537", DeviceContact.toT9Key("Müller"))
        assertEquals("", DeviceContact.searchDigits("alice12@example.org", dialpadOnly = true))
    }

    @Test fun supplementaryDigitsAndSipHosts() {
        val query = TelephoneSearch.parseQuery("𝟟𝟠")
        assertTrue(TelephoneSearch.matchesContact(DeviceContact("x", "Shop", "7-8"), query))
        val extension = DeviceContact("x", "Office", "7@pbx8.example")
        assertFalse(TelephoneSearch.matchesContact(extension, TelephoneSearch.parseQuery("78")))
        assertTrue(TelephoneSearch.matchesContact(extension, TelephoneSearch.parseQuery("7")))
    }
}
